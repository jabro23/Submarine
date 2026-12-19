package app.submarine.push

import android.util.Base64
import app.submarine.BuildConfig
import app.submarine.core.codec
import app.submarine.net.Identity
import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable internal data class RelayDescriptor(
    val version:Int,val relayId:String,val databaseUrl:String,val authProjectId:String,val fcmProjectId:String,
    val androidPackage:String,val relayPublicKey:String,val relaySigningKey:String
) {
    fun validate(firebase:PushFirebaseConfig,packageName:String) {
        require(version==2 && relayId.isHex(32) && authProjectId==firebase.project && fcmProjectId==firebase.project && androidPackage==packageName)
        val uri=URI(databaseUrl)
        require(uri.scheme=="https" && uri.port==-1 && uri.userInfo==null && uri.rawQuery==null && uri.rawFragment==null && uri.rawPath.isNullOrEmpty())
        require(uri.host?.matches(Regex("[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:firebaseio\\.com|firebasedatabase\\.app)"))==true)
        require(sprDecode(relayPublicKey).size==32 && sprDecode(relaySigningKey).size==32)
    }
    fun fingerprint()=MessageDigest.getInstance("SHA-256").digest(sprDecode(relaySigningKey)).toHex()
}

@Serializable internal data class RelayTicket(val descriptor:RelayDescriptor,val device:String,val epoch:String,val until:Long,val customToken:String)

internal fun relayTicketFromQr(payload:String):String {
    val prefix="submarine-push-v2:"
    require(payload.length<=4096 && payload.startsWith(prefix))
    return payload.removePrefix(prefix).also { require(it.startsWith("{") && it.endsWith("}")) }
}

@Serializable internal data class PushSession(
    val descriptor:RelayDescriptor,val device:String,val epoch:String,val profile:String,val refreshToken:String,
    val until:Long,val registered:Boolean=false,val registrationKey:String="",val deviceStatisticsSupported:Boolean=false
)
@Serializable internal data class PushSettingsRecord(val active:PushSession?=null,val revocations:List<PushSession> = emptyList(),
    val paused:Boolean=false)

internal data class PushFirebaseConfig(val project:String,val sender:String,val app:String,val key:String) {
    companion object {
        fun forPackage(packageName:String):PushFirebaseConfig?=runCatching {
            val config=JSONObject(BuildConfig.FIREBASE_CLIENT)
            val app=config.getJSONObject("apps").getJSONObject(packageName)
            PushFirebaseConfig(config.getString("project"),config.getString("sender"),app.getString("app"),app.getString("key"))
        }.getOrNull()
    }
}
internal fun String.isHex(length:Int)=length==this.length && all { it in '0'..'9' || it in 'a'..'f' }
private val rng=SecureRandom()
private val sprFlags=Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE
internal fun sprEncode(data:ByteArray):String=Base64.encodeToString(data,sprFlags)
internal fun sprDecode(value:String):ByteArray=Base64.decode(value,sprFlags).also { require(sprEncode(it)==value) }
private fun ByteArray.toHex()=joinToString("") { "%02x".format(it.toInt() and 255) }
private fun randomId()=ByteArray(16).also(rng::nextBytes).toHex()

internal fun readRelayRecord(descriptor:RelayDescriptor,record:JSONObject):JSONObject {
    val data=record.getString("data")
    require(data.length<=8192)
    val payload="submarine-push/record/v2\n$data".toByteArray(Charsets.US_ASCII)
    val verifier=Ed25519Signer().apply {
        init(false,Ed25519PublicKeyParameters(sprDecode(descriptor.relaySigningKey),0)); update(payload,0,payload.size)
    }
    require(verifier.verifySignature(sprDecode(record.getString("signature"))))
    return JSONObject(sprDecode(data).decodeToString())
}

internal data class PushRequest(val id:String,val payload:JSONObject)
internal fun pushRequest(session:PushSession,identity:Identity,kind:String,op:String,body:JSONObject,now:Long=System.currentTimeMillis()):PushRequest {
    require(identity.id==session.profile)
    val id=randomId()
    val expiration=now+if(kind=="call") 25_000 else 120_000
    val context=listOf("submarine-push/request/v2",session.descriptor.relayId,session.device,kind,session.epoch,id,op,now,expiration)
        .joinToString("\n")
    val private=X25519PrivateKeyParameters(rng)
    val shared=ByteArray(32)
    X25519Agreement().apply {
        init(private); calculateAgreement(X25519PublicKeyParameters(sprDecode(session.descriptor.relayPublicKey),0),shared,0)
    }
    val hkdf=Mac.getInstance("HmacSHA256")
    hkdf.init(SecretKeySpec(ByteArray(32),"HmacSHA256"))
    val extract=hkdf.doFinal(shared)
    hkdf.init(SecretKeySpec(extract,"HmacSHA256"))
    val aes=hkdf.doFinal("submarine-push/token/v2".toByteArray(Charsets.US_ASCII)+byteArrayOf(1))
    val nonce=ByteArray(12).also(rng::nextBytes)
    val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE,SecretKeySpec(aes,"AES"),GCMParameterSpec(128,nonce)); updateAAD(context.toByteArray(Charsets.US_ASCII))
    }
    val box=sprEncode(private.generatePublicKey().encoded+nonce+cipher.doFinal(body.toString().toByteArray()))
    require(box.length<=20000)
    val signature=sprEncode(identity.sign("$context\n$box".toByteArray(Charsets.US_ASCII)))
    val request=JSONObject().put("epoch",session.epoch).put("id",id).put("op",op).put("iat",now).put("exp",expiration)
        .put("box",box).put("sig",signature)
    return PushRequest(id,JSONObject().put("request",request))
}

internal class RelayHttpError(val code:Int):IOException()
internal data class PushAuth(val token:String,val refresh:String,val until:Long,val device:String)

internal class RelayApi(private val settings:PushFirebaseConfig) {
    private fun encode(value:String)=URLEncoder.encode(value,"UTF-8")
    private fun request(url:String,method:String="GET",body:String?=null,type:String="application/json"):String {
        val connection=URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.useCaches=false
            connection.connectTimeout=4000
            connection.readTimeout=5000
            connection.requestMethod=method
            if(body!=null) {
                val data=body.toByteArray()
                connection.doOutput=true
                connection.setRequestProperty("Content-Type",type)
                connection.setFixedLengthStreamingMode(data.size)
                connection.outputStream.use { it.write(data) }
            }
            val response=connection.responseCode
            if(response !in 200..299) throw RelayHttpError(response)
            return connection.inputStream.use { source ->
                val result=java.io.ByteArrayOutputStream()
                val buffer=ByteArray(4096)
                while(true) {
                    val read=source.read(buffer)
                    if(read<0) break
                    check(result.size()+read<=32768)
                    result.write(buffer,0,read)
                }
                result.toString("UTF-8")
            }
        } finally { connection.disconnect() }
    }
    private fun address(relay:RelayDescriptor,path:String,auth:String?=null)=
        "${relay.databaseUrl}/spr_v2/${relay.relayId}/$path.json"+(auth?.let { "?print=silent&auth=${encode(it)}" } ?: "")

    fun exchange(ticket:RelayTicket):PushAuth {
        val url="https://identitytoolkit.googleapis.com/v1/accounts:signInWithCustomToken?key=${encode(settings.key)}"
        val body=JSONObject().put("token",ticket.customToken).put("returnSecureToken",true)
        val result=JSONObject(request(url,"POST",body.toString()))
        val token=result.getString("idToken")
        val claims=JSONObject(sprDecode(token.split('.')[1]).decodeToString())
        require(claims.getString("sub")==ticket.device && claims.getString("aud")==settings.project &&
            claims.getString("spr_relay")==ticket.descriptor.relayId && claims.getString("spr_epoch")==ticket.epoch)
        return PushAuth(token,result.getString("refreshToken"),System.currentTimeMillis()+result.getLong("expiresIn")*1000,ticket.device)
    }
    fun refresh(session:PushSession):PushAuth {
        val url="https://securetoken.googleapis.com/v1/token?key=${encode(settings.key)}"
        val body="grant_type=refresh_token&refresh_token=${encode(session.refreshToken)}"
        val result=JSONObject(request(url,"POST",body,"application/x-www-form-urlencoded"))
        require(result.getString("user_id")==session.device && result.getString("project_id")==settings.sender)
        return PushAuth(result.getString("id_token"),result.getString("refresh_token"),
            System.currentTimeMillis()+result.getLong("expires_in")*1000,session.device)
    }
    fun heartbeat(relay:RelayDescriptor,token:String,now:Long=System.currentTimeMillis()):Boolean {
        val url="${address(relay,"info")}?auth=${encode(token)}"
        val signed=readRelayRecord(relay,JSONObject(request(url)))
        require(signed.getLong("issuedAt") in now-180_000..now+10_000 && signed.getLong("until")>now)
        require(codec.decodeFromString<RelayDescriptor>(signed.getJSONObject("descriptor").toString())==relay)
        return signed.optBoolean("pairingQueue")
    }
    fun submit(session:PushSession,token:String,kind:String,data:PushRequest) {
        request(address(session.descriptor,"queue/${session.device}/$kind",token),"PUT",data.payload.toString())
    }
    fun submitPairing(session:PushSession,token:String,approval:String) {
        request(address(session.descriptor,"pairingBox/${session.device}/request",token),"PUT",
            JSONObject().put("data",approval).toString())
    }
    fun pairingReply(session:PushSession,token:String):JSONObject? {
        val result=request("${address(session.descriptor,"pairingBox/${session.device}/reply")}?auth=${encode(token)}")
        return if(result=="null") null else JSONObject(result)
    }
    fun clearPairingReply(session:PushSession,token:String) {
        request(address(session.descriptor,"pairingBox/${session.device}/reply",token),"DELETE")
    }
    fun enrollmentSummary(session:PushSession,token:String):JSONObject? {
        val result=request("${address(session.descriptor,"status/${session.device}/enrollment")}?auth=${encode(token)}")
        if(result=="null") return null
        val status=readRelayRecord(session.descriptor,JSONObject(result))
        val now=System.currentTimeMillis()
        val issued=status.getLong("issuedAt")
        val until=status.getLong("until")
        require(status.getString("device")==session.device && status.getString("epoch")==session.epoch)
        if(issued>now+5_000 || until<=now || until-issued !in 1L..90_000L) return null
        require(status.getInt("pending") in 0..MAX_PAIRING_WAITING)
        return status
    }
    fun status(session:PushSession,token:String):JSONObject? {
        val url="${session.descriptor.databaseUrl}/spr_v2/${session.descriptor.relayId}/status/${session.device}.json?auth=${encode(token)}"
        val result=request(url)
        if(result=="null") return null
        val response=readRelayRecord(session.descriptor,JSONObject(result))
        require(response.getString("device")==session.device && response.getString("profile")==session.profile &&
            response.getString("relayId")==session.descriptor.relayId)
        return response
    }
}
