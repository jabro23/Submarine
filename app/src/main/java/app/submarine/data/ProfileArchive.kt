package app.submarine.data

import app.submarine.core.*
import app.submarine.net.SignerRecord
import java.io.*
import java.security.SecureRandom
import javax.crypto.*
import javax.crypto.spec.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable internal data class TransferProfile(
    val signer:SignerRecord,val cloud:ByteArray,val name:String,val status:String,val avatar:String,
    val contacts:List<Peer>,val diskPath:String,val diskUrl:String,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val xWing:ByteArray?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val exportedAt:Long=0L,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groups:List<ProfileGroup> = emptyList()
)

@Serializable internal data class ProfileGroup(
    val id:String,val admin:String,val title:String,val members:Set<String>,val pending:Set<String>,
    val invited:Boolean,val version:Long,val status:String,val statusVersion:Long,val memberNames:Map<String,String>,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val scopedInvitationKeys:Map<String,Invitation> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val relay:ProfileGroupRelay?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val openRelayRequests:List<GroupInvitationProposal> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val invitationVersion:Long=0,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val noAdminRelay:Boolean=false
) {
    constructor(group:SubGroup):this(group.id,group.admin,group.title,group.members,group.pending,
        group.invited,group.version,group.status,group.statusVersion,
        group.memberNames.filter { (id,name) -> id in group.members && name.length in 1..32 },
        group.scopedInvitationKeys.filterKeys { it in group.members },
        if(group.invited && group.relayBroker!=null && group.relayRequest!=null)
            ProfileGroupRelay(group.relayBroker,group.relayRequest,group.relayExpiresAt,group.relayAccepted) else null,
        group.invitationProposals.filter { it.relayVersion>0 && it.status==GroupProposalStatus.SENT && it.target in group.pending },
        group.invitationVersion.takeIf { group.invited } ?: 0,group.noAdminRelay)

    fun restore()=SubGroup(id,admin,title,members,pending,invited,version=version,
        status=status,statusVersion=statusVersion,memberNames=memberNames,scopedInvitationKeys=scopedInvitationKeys,
        invitationVersion=invitationVersion,invitationProposals=openRelayRequests,
        relayBroker=relay?.broker,relayRequest=relay?.request,relayExpiresAt=relay?.expiresAt ?: 0,
        relayAccepted=relay?.accepted==true,noAdminRelay=noAdminRelay)
}
@Serializable internal data class ProfileGroupRelay(val broker:String,val request:String,val expiresAt:Long,val accepted:Boolean)
@Serializable internal data class RouterBotProfile(
    val identity:String,val signer:SignerRecord,val cloud:ByteArray,
    val name:String,val status:String,val icon:String,val admin:Peer,val group:ProfileGroup,
    val diskPath:String,val token:String,val exportedAt:Long,val avatar:String="",val diskUrl:String="",
    val directInvitation:String=""
)
internal object ProfileArchive {
    // Version 1 fixes both the KDF cost and authenticated header format.
    private val header="SubmarineProfile\u0001".toByteArray()
    private val botHeader="SubmarineBot\u0001".toByteArray()
    private const val limit=1024*1024
    private fun cipher(mode:Int,password:CharArray,salt:ByteArray,iv:ByteArray,aad:ByteArray=header):Cipher {
        val spec=PBEKeySpec(password,salt,600_000,256)
        val key=try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally {spec.clearPassword()}
        return try { Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode,SecretKeySpec(key,"AES"),GCMParameterSpec(128,iv));updateAAD(aad)
        } } finally {key.fill(0)}
    }
    fun write(profile:TransferProfile,password:CharArray,output:OutputStream) {
        write(codec.encodeToString(profile).toByteArray(),password,output,header)
    }

    fun writeBot(profile:RouterBotProfile,password:CharArray,output:OutputStream) {
        write(codec.encodeToString(profile).toByteArray(),password,output,botHeader)
    }

    private fun write(plain:ByteArray,password:CharArray,output:OutputStream,magic:ByteArray) {
        try {
            require(password.size>=10)
            val random=SecureRandom()
            val salt=ByteArray(16).also(random::nextBytes)
            val iv=ByteArray(12).also(random::nextBytes)
            require(plain.size<=limit)
            val encrypted=cipher(Cipher.ENCRYPT_MODE,password,salt,iv,magic).doFinal(plain)
            output.write(magic);output.write(salt);output.write(iv);output.write(encrypted)
        } finally {plain.fill(0)}
    }
    fun read(password:CharArray,input:InputStream):TransferProfile =
        read(password,input,header) { codec.decodeFromString<TransferProfile>(it) }

    fun readBot(password:CharArray,input:InputStream):RouterBotProfile =
        read(password,input,botHeader) { codec.decodeFromString<RouterBotProfile>(it) }

    private fun <T> read(password:CharArray,input:InputStream,magic:ByteArray,decode:(String)->T):T {
        val stream=DataInputStream(input)
        require(ByteArray(magic.size).also(stream::readFully).contentEquals(magic)) {"Неизвестный формат файла профиля"}
        val salt=ByteArray(16).also(stream::readFully)
        val iv=ByteArray(12).also(stream::readFully)
        val encrypted=ByteArrayOutputStream()
        val buffer=ByteArray(8192)
        while(true) {
            val count=stream.read(buffer)
            if(count<0) break
            require(encrypted.size()+count<=limit+16) {"Слишком большой файл профиля"}
            encrypted.write(buffer,0,count)
        }
        val plain=try { cipher(Cipher.DECRYPT_MODE,password,salt,iv,magic).doFinal(encrypted.toByteArray()) }
            catch(e:BadPaddingException) {throw IllegalArgumentException("Неверный пароль или файл повреждён",e)}
        return try { decode(plain.toString(Charsets.UTF_8)) } finally {plain.fill(0)}
    }
}
