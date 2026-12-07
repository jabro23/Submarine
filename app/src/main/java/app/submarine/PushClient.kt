package app.submarine

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobWorkItem
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.util.Base64
import androidx.core.content.ContextCompat
import app.submarine.core.groupDiskPeers
import app.submarine.net.digest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

internal data class PushWake(val kind:String,val hint:String,val expires:Long) {
    val call get()=kind=="call"
    fun valid(now:Long=System.currentTimeMillis())=
        kind in setOf("call","message") && hint.matches(Regex("[a-f0-9]{64}")) && expires in now..now+300_000
    fun intent()=Intent().putExtra("kind",kind).putExtra("hint",hint).putExtra("expires",expires)
    companion object {
        fun parse(data:Map<String,String>):PushWake? {
            if(data["submarine"]!="1") return null
            return PushWake(data["kind"].orEmpty(),data["hint"].orEmpty(),data["expires"]?.toLongOrNull() ?: return null)
                .takeIf { it.valid() }
        }
        fun from(intent:Intent)=PushWake(intent.getStringExtra("kind").orEmpty(),intent.getStringExtra("hint").orEmpty(),
            intent.getLongExtra("expires",0)).takeIf { it.valid() }
    }
}

internal fun pushHint(recipient:String,sender:String):String =
    digest("submarine-push-v1/$recipient/$sender".encodeToByteArray())

internal fun pushRelayAddress(input:String):String? {
    val value=input.trim()
    if(value.length !in 1..512) return null
    val uri=runCatching { URI(value) }.getOrNull() ?: return null
    val host=uri.host?.lowercase(Locale.ROOT) ?: return null
    if(!uri.scheme.equals("https",ignoreCase=true) || uri.rawUserInfo!=null ||
        uri.rawQuery!=null || uri.rawFragment!=null || (uri.port!=-1 && uri.port !in 1..65535)) return null
    val path=uri.rawPath.trimEnd('/').removeSuffix("/v1")
    if(!path.matches(Regex("(/[A-Za-z0-9._~-]+)*")) || path.split('/').any { it=="." || it==".." }) return null
    val port=uri.port.takeIf { it!=-1 && it!=443 }?.let { ":$it" }.orEmpty()
    return "https://$host$port$path"
}

internal data class PushSettings(val address:String,val active:Boolean) {
    val endpoint get()=address.takeIf { active && it.isNotEmpty() }
}

internal enum class PushRegistration { CONNECTING, CONNECTED, RETRYING }

internal class PushClient(private val app:SubmarineApp) {
    private val preferences=app.getSharedPreferences("push-wakeup",0)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val token=MutableStateFlow<String?>(null)
    val defaultAddress=pushRelayAddress(BuildConfig.PUSH_RELAY).orEmpty()
    val settings=MutableStateFlow(PushSettings(
        preferences.getString("relay",defaultAddress).orEmpty(),
        BuildConfig.PUSH_CONFIGURED && preferences.getBoolean("enabled",true)))
    val enabled get()=settings.value.endpoint!=null
    val registration=MutableStateFlow(PushRegistration.CONNECTING)
    private val pending=ConcurrentHashMap.newKeySet<String>()
    private val messageSends=kotlinx.coroutines.sync.Semaphore(2)
    private val callSends=kotlinx.coroutines.sync.Semaphore(1)

    fun start() {
        if(!BuildConfig.PUSH_CONFIGURED) return
        scope.launch {
            combine(settings,BackgroundConnection.visibleState) { config,visible -> config.endpoint!=null && visible }
                .distinctUntilChanged().collectLatest { active ->
                    if(active) while(token.value==null) {
                        PushPlatform.requestToken(app)
                        delay(60_000L)
                    }
                }
        }
        scope.launch {
            val repo=app.repository
            repo.ready.first { it }
            val rules=repo.state.map { state ->
                val owner=repo.identity.id
                val contacts=state.peers.asSequence().filter { it.diskUrl.isNotEmpty() }.map { pushHint(owner,it.id) }.sorted().toList()
                val messages=state.groupDiskPeers(owner).map { pushHint(owner,it.id) }.sorted()
                Pair(contacts.takeIf { state.callsEnabled }.orEmpty().take(4096),messages.take(4096))
            }.distinctUntilChanged()
            combine(settings,token,rules) { config,value,allow -> Triple(config.endpoint,value,allow) }
                .collectLatest { (endpoint,value,allow) ->
                while(isActive) {
                    val previous=preferences.getString("registered_relay",null)
                        ?: defaultAddress.takeIf { it.isNotEmpty() && preferences.getBoolean("registered",false) }
                    if(previous!=null && previous!=endpoint) {
                        try {
                            request(previous,"revoke",JSONObject())
                            preferences.edit().remove("registered_relay").remove("registered").apply()
                        } catch(e:CancellationException) { throw e }
                        catch(_:Exception) {
                            if(endpoint==null || value==null) {
                                delay(60_000L)
                                continue
                            }
                        }
                    }
                    if(endpoint==null || value==null) break
                    val success=try {
                        request(endpoint,"register",JSONObject().put("token",value)
                            .put("calls",JSONArray(allow.first)).put("messages",JSONArray(allow.second)))
                        preferences.edit().putString("registered_relay",endpoint).remove("registered").apply()
                        true
                    } catch(e:CancellationException) { throw e }
                    catch(_:Exception) { false }
                    if(settings.value.endpoint==endpoint) {
                        registration.value=if(success) PushRegistration.CONNECTED else PushRegistration.RETRYING
                    }
                    delay(if(success) 24*60*60*1000L else 60_000L)
                }
            }
        }
    }

    fun tokenChanged(value:String) { if(value.length in 1..4096) token.value=value }

    fun tokenUnavailable() {
        if(enabled && token.value==null) registration.value=PushRegistration.RETRYING
    }

    fun networkAvailable() {
        if(enabled && token.value==null) PushPlatform.requestToken(app)
    }

    fun setEnabled(value:Boolean) {
        if(!BuildConfig.PUSH_CONFIGURED) return
        val config=settings.value
        if(config.address.isEmpty() || config.active==value) return
        registration.value=PushRegistration.CONNECTING
        preferences.edit().putBoolean("enabled",value).apply()
        settings.value=config.copy(active=value)
    }

    fun setAddress(input:String) {
        if(!BuildConfig.PUSH_CONFIGURED) return
        val address=if(input.isBlank()) "" else pushRelayAddress(input) ?: return
        val config=PushSettings(address,address.isNotEmpty())
        if(config==settings.value) return
        registration.value=PushRegistration.CONNECTING
        preferences.edit().putString("relay",address).putBoolean("enabled",config.active).apply()
        settings.value=config
    }

    fun notifyPublished(peer:String,call:Boolean) {
        val endpoint=settings.value.endpoint ?: return
        val kind=if(call) "call" else "message"
        val key="$kind/$peer"
        if(pending.size>=256 || !pending.add(key)) return
        scope.launch {
            var claimed=false
            try {
                if(!call) delay(900)
                val sends=if(call) callSends else messageSends
                sends.acquire()
                try {
                    // A publication during the request schedules a later wake.
                    pending.remove(key)
                    claimed=true
                    if(settings.value.endpoint==endpoint) {
                        request(endpoint,"wake",JSONObject().put("recipient",peer).put("kind",kind))
                    }
                }
                finally { sends.release() }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* The encrypted publication remains available for ordinary sync. */ }
            finally { if(!claimed) pending.remove(key) }
        }
    }

    fun receive(wake:PushWake,highPriority:Boolean) {
        if(!enabled || !wake.valid()) return
        if(wake.call && highPriority && !BackgroundConnection.visible) {
            val intent=wake.intent().setClass(app,PushCallWakeService::class.java)
            if(runCatching { ContextCompat.startForegroundService(app,intent) }.isSuccess) return
        }
        enqueue(wake)
    }

    fun enqueue(wake:PushWake) {
        val scheduler=app.getSystemService(JobScheduler::class.java)
        val job=JobInfo.Builder(if(wake.call) 3121 else 3120,ComponentName(app,PushWakeJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        if(wake.call && Build.VERSION.SDK_INT>=31) {
            val result=runCatching { scheduler.enqueue(job.setExpedited(true).build(),JobWorkItem(wake.intent())) }.getOrNull()
            if(result==JobScheduler.RESULT_SUCCESS) return
            job.setExpedited(false)
        }
        runCatching { scheduler.enqueue(job.build(),JobWorkItem(wake.intent())) }
    }

    private fun request(endpoint:String,operation:String,body:JSONObject) {
        val identity=app.repository.identity
        body.put("operation",operation).put("issued",System.currentTimeMillis()).put("nonce",UUID.randomUUID().toString())
        val bytes=body.toString().encodeToByteArray()
        fun encode(value:ByteArray)=Base64.encodeToString(value,Base64.NO_WRAP)
        val envelope=JSONObject().put("key",encode(identity.publicKeyBytes)).put("proof",encode(identity.sign(bytes)))
            .put("data",encode(bytes)).toString().encodeToByteArray()
        val connection=URI("$endpoint/v1").toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.requestMethod="POST"
            connection.connectTimeout=3_000
            connection.readTimeout=4_000
            connection.doOutput=true
            connection.setRequestProperty("Content-Type","application/json")
            connection.setFixedLengthStreamingMode(envelope.size)
            connection.outputStream.use { it.write(envelope) }
            check(connection.responseCode==204) { "Push relay did not accept the request" }
        } finally { connection.disconnect() }
    }
}
