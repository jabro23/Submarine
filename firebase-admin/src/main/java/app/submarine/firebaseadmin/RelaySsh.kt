package app.submarine.firebaseadmin

import android.content.Context
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal data class RelayConnection(val host:String,val port:Int,val fingerprint:String) {
    val valid:Boolean get()=host.matches(Regex("[A-Za-z0-9][A-Za-z0-9.:-]{0,252}")) &&
        port in 1..65535 && fingerprint.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))
}
private val pastedFingerprint=Regex("(?i)\\bFingerprint:\\s*SHA256:([A-Za-z0-9+/]{43})(?=$|\\s|=)")
private val singleFingerprint=Regex("(?i)(?:SHA256:)?([A-Za-z0-9+/]{43})=?")

internal fun normalizeRelayFingerprint(raw:String):String? {
    val value=raw.trim()
    val match=singleFingerprint.matchEntire(value) ?: pastedFingerprint.findAll(value).toList().singleOrNull() ?: return null
    return "SHA256:"+match.groupValues[1]
}

internal class RelayHostKeyMismatch:Exception()
internal class RelayKeyNotAuthorized:Exception()
internal class RelayUnreachable:Exception()

internal data class Device(val id:String,val status:String,val until:Long,val wake:Int,val call:Int,val name:String,val model:String,
    val profile:String)
internal data class EnrollmentRequest(val nonce:String,val profile:String,val expires:Long,val decision:String)
internal data class EnrollmentProfile(val id:String,val allowed:Boolean,val withdrawn:Boolean,val blocked:Boolean)
internal data class RelayStatus(val devices:List<Device>,val operatorConfigured:Boolean,
    val enrollmentMode:String?,val requests:List<EnrollmentRequest>,val profiles:List<EnrollmentProfile>?,
    val testPush:Boolean,val requestDeviceInfo:Boolean,val batchApproval:Boolean)

internal fun matchesDeviceQuery(terms:List<String>,vararg values:String):Boolean =
    terms.all { term -> values.any { it.contains(term,ignoreCase=true) } }

internal fun relayCommand(id:String?=null):String = if(id==null) "status" else {
    require(id.matches(Regex("[a-f0-9]{64}")))
    "revoke $id"
}
internal fun testPushCommand(id:String):String = deviceSignalCommand("test-push",id)
internal fun deviceInfoCommand(id:String):String = deviceSignalCommand("device-info",id)
private fun deviceSignalCommand(command:String,id:String):String {
    require(id.matches(Regex("[a-f0-9]{64}")))
    return "$command $id"
}
internal fun enrollmentDecision(nonce:String,approve:Boolean):String {
    require(nonce.matches(Regex("[a-f0-9]{32}")))
    return "${if(approve) "approve" else "reject"} $nonce"
}
internal fun enrollmentBatch(nonces:List<String>):String {
    require(nonces.size in 2..8 && nonces.distinct().size==nonces.size)
    require(nonces.all { it.matches(Regex("[a-f0-9]{32}")) })
    return nonces.joinToString(" ",prefix="approve-batch ")
}
internal fun enrollmentPermission(profile:String,allowed:Boolean):String {
    require(profile.matches(Regex("[a-f0-9]{64}")))
    return "${if(allowed) "allow-enrollment" else "deny-enrollment"} $profile"
}
internal fun unblockProfile(profile:String):String {
    require(profile.matches(Regex("[a-f0-9]{64}")))
    return "unblock $profile"
}

internal class RelaySsh(context:Context) {
    private val secret=AtomicFile(File(context.noBackupFilesDir,"relay-admin-rsa-key"))
    private val legacySecret=AtomicFile(File(context.noBackupFilesDir,"relay-admin-key"))
    private val alias="submarine-relay-admin-key"

    private fun wrappingKey():SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun readIdentity(file:AtomicFile,key:SecretKey):ByteArray {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        val stored=file.readFully()
        check(stored.size>28)
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,stored.copyOfRange(0,12)))
        return cipher.doFinal(stored,12,stored.size-12)
    }

    @Synchronized private fun identity():ByteArray {
        val key=wrappingKey()
        if(secret.baseFile.exists()) return readIdentity(secret,key)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        val pair=KeyPair.genKeyPair(JSch(),KeyPair.RSA,3072)
        val plain=try { ByteArrayOutputStream().also(pair::writePrivateKey).toByteArray() }
            finally { pair.dispose() }
        try {
            cipher.init(Cipher.ENCRYPT_MODE,key)
            check(cipher.iv.size==12)
            val stream=secret.startWrite()
            try {
                stream.write(cipher.iv)
                stream.write(cipher.doFinal(plain))
                secret.finishWrite(stream)
            } catch(error:Exception) {
                secret.failWrite(stream)
                throw error
            }
            return plain
        } catch(error:Exception) {
            plain.fill(0)
            throw error
        }
    }

    fun authorizedKey():String {
        val privateKey=identity()
        try {
            val pair=KeyPair.load(JSch(),privateKey,null)
            return try {
                val publicKey=ByteArrayOutputStream().also { pair.writePublicKey(it,"submarine-firebase-admin") }
                    .toString("US-ASCII").trim()
                "no-port-forwarding,no-agent-forwarding,no-X11-forwarding,no-pty," +
                    "command=\"/usr/bin/python3 -B /root/submarine_push/relay-admin-ssh.py\" $publicKey"
            } finally { pair.dispose() }
        } finally { privateKey.fill(0) }
    }

    fun status(connection:RelayConnection):RelayStatus {
        val result=JSONObject(execute(connection,relayCommand()))
        val list=result.getJSONArray("devices")
        require(list.length()<=128)
        val requests=result.optJSONArray("enrollmentRequests")
        val size=requests?.length() ?: 0
        require(size<=8)
        return RelayStatus(List(list.length()) { index ->
            val row=list.getJSONObject(index)
            Device(row.getString("id"),row.getString("status"),row.getLong("until"),
                row.getInt("wake"),row.getInt("call"),row.optString("name").take(160),row.optString("model").take(128),
                row.optString("profile").takeIf { it.matches(Regex("[a-f0-9]{64}")) }.orEmpty())
        },result.getBoolean("operatorConfigured"),result.optString("enrollmentMode").takeIf { it in setOf("manual","automatic","first-time") },
            List(size) { index ->
                val row=checkNotNull(requests).getJSONObject(index)
                EnrollmentRequest(row.getString("nonce"),row.getString("profile"),row.getLong("expires"),row.getString("decision"))
            },result.optJSONArray("enrollmentProfiles")?.let { values ->
                require(values.length()<=128)
                List(values.length()) { index ->
                    val row=values.getJSONObject(index)
                    EnrollmentProfile(row.getString("profile"),row.getBoolean("allowed"),row.getBoolean("withdrawn"),row.getBoolean("blocked"))
                }
            },result.optBoolean("testPush"),result.optBoolean("requestDeviceInfo"),result.optBoolean("batchApproval"))
    }

    fun revoke(connection:RelayConnection,id:String) {
        execute(connection,relayCommand(id))
    }

    fun testPush(connection:RelayConnection,id:String):String = execute(connection,testPushCommand(id)).trim()
    fun requestDeviceInfo(connection:RelayConnection,id:String):String = execute(connection,deviceInfoCommand(id)).trim()

    fun decide(connection:RelayConnection,nonce:String,approve:Boolean) {
        execute(connection,enrollmentDecision(nonce,approve))
    }

    fun approveBatch(connection:RelayConnection,nonces:List<String>) {
        execute(connection,enrollmentBatch(nonces))
    }

    fun setEnrollmentMode(connection:RelayConnection,mode:String) {
        require(mode in setOf("manual","automatic","first-time"))
        execute(connection,"mode $mode")
    }

    fun setEnrollmentPermission(connection:RelayConnection,profile:String,allowed:Boolean) {
        execute(connection,enrollmentPermission(profile,allowed))
    }

    fun unblock(connection:RelayConnection,profile:String) {
        execute(connection,unblockProfile(profile))
    }

    private fun execute(connection:RelayConnection,command:String):String {
        require(connection.valid)
        val client=JSch()
        var hostMismatch=false
        client.hostKeyRepository=object:HostKeyRepository {
            override fun check(host:String,key:ByteArray):Int {
                val hash=MessageDigest.getInstance("SHA-256").digest(key)
                val fingerprint="SHA256:"+Base64.encodeToString(hash,Base64.NO_WRAP or Base64.NO_PADDING)
                hostMismatch=fingerprint!=connection.fingerprint
                return if(hostMismatch) HostKeyRepository.CHANGED else HostKeyRepository.OK
            }
            override fun add(hostkey:HostKey,userinfo:UserInfo?)=Unit
            override fun remove(host:String,type:String)=Unit
            override fun remove(host:String,type:String,key:ByteArray)=Unit
            override fun getKnownHostsRepositoryID()="pinned-fingerprint"
            override fun getHostKey():Array<HostKey> = emptyArray()
            override fun getHostKey(host:String?,type:String?):Array<HostKey> = emptyArray()
        }
        fun addIdentity(name:String,key:ByteArray) {
            try { client.addIdentity(name,key,null,null) } finally { key.fill(0) }
        }
        addIdentity("relay-admin",identity())
        if(legacySecret.baseFile.exists()) {
            addIdentity("relay-admin-legacy",readIdentity(legacySecret,wrappingKey()))
        }
        val session=client.getSession("root",connection.host,connection.port)
        try {
            session.setConfig("StrictHostKeyChecking","yes")
            session.setConfig("PreferredAuthentications","publickey")
            session.setConfig("PubkeyAcceptedAlgorithms","rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256")
            try { session.connect(8_000) } catch(error:JSchException) {
                if(hostMismatch) throw RelayHostKeyMismatch()
                if(error.message.orEmpty().startsWith("Auth fail",ignoreCase=true)) throw RelayKeyNotAuthorized()
                throw RelayUnreachable()
            }
            val channel=session.openChannel("exec") as ChannelExec
            try {
                channel.setCommand(command)
                val input=channel.inputStream
                channel.connect(8_000)
                val result=ByteArrayOutputStream()
                val buffer=ByteArray(4096)
                val deadline=SystemClock.elapsedRealtime()+25_000
                while(true) {
                    while(input.available()>0) {
                        val read=input.read(buffer)
                        if(read<0) break
                        check(result.size()+read<=384*1024)
                        result.write(buffer,0,read)
                    }
                    if(channel.isClosed && input.available()==0) break
                    check(SystemClock.elapsedRealtime()<deadline)
                    Thread.sleep(25)
                }
                check(channel.exitStatus==0)
                return result.toString("UTF-8")
            } finally { channel.disconnect() }
        } finally { session.disconnect(); client.removeAllIdentity() }
    }
}
