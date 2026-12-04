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
    val exportedAt:Long=0L
)

internal object ProfileArchive {
    // Version 1 fixes both the KDF cost and authenticated header format.
    private val header="SubmarineProfile\u0001".toByteArray()
    private const val limit=1024*1024
    private fun cipher(mode:Int,password:CharArray,salt:ByteArray,iv:ByteArray):Cipher {
        val spec=PBEKeySpec(password,salt,600_000,256)
        val key=try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally {spec.clearPassword()}
        return try { Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode,SecretKeySpec(key,"AES"),GCMParameterSpec(128,iv));updateAAD(header)
        } } finally {key.fill(0)}
    }
    fun write(profile:TransferProfile,password:CharArray,output:OutputStream) {
        require(password.size>=10)
        val random=SecureRandom()
        val salt=ByteArray(16).also(random::nextBytes)
        val iv=ByteArray(12).also(random::nextBytes)
        val plain=codec.encodeToString(profile).toByteArray()
        try {
            require(plain.size<=limit)
            val encrypted=cipher(Cipher.ENCRYPT_MODE,password,salt,iv).doFinal(plain)
            output.write(header);output.write(salt);output.write(iv);output.write(encrypted)
        } finally {plain.fill(0)}
    }
    fun read(password:CharArray,input:InputStream):TransferProfile {
        val stream=DataInputStream(input)
        require(ByteArray(header.size).also(stream::readFully).contentEquals(header)) {"Неизвестный формат файла профиля"}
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
        val plain=try { cipher(Cipher.DECRYPT_MODE,password,salt,iv).doFinal(encrypted.toByteArray()) }
            catch(e:BadPaddingException) {throw IllegalArgumentException("Неверный пароль или файл повреждён",e)}
        return try {codec.decodeFromString<TransferProfile>(plain.toString(Charsets.UTF_8))} finally {plain.fill(0)}
    }
}
