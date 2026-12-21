package app.submarine.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.content.Context
import android.content.pm.PackageManager
import app.submarine.BuildConfig
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.core.VaultState
import app.submarine.core.codec
import app.submarine.data.EncryptedFiles
import app.submarine.net.digest
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class RelayStage { OFF, CONNECTING, REGISTERED, OFFLINE, INCOMPATIBLE, AUTH_FAILED, UNCONFIRMED, REVOKE_PENDING }
internal enum class FirebaseStage { UNCONFIGURED, NO_PLAY_SERVICES, OFF, CHECKING, TOKEN_READY, UNAVAILABLE }
internal data class RelayUiState(val enabled:Boolean=false,val stage:RelayStage=RelayStage.OFF,val fingerprint:String="",
    val firebase:FirebaseStage=FirebaseStage.OFF,val receivedPush:Boolean=false)

private class PushLane(private val capacity:Int,private val ttl:Long) {
    val signal=Channel<Unit>(Channel.CONFLATED)
    private val pending=linkedMapOf<String,Long>()
    fun offer(peer:String,deadline:Long=System.currentTimeMillis()+ttl) = synchronized(pending) {
        if(peer in pending || pending.size<capacity) pending[peer]=maxOf(pending[peer] ?: 0L,deadline)
        signal.trySend(Unit)
    }
    fun drain():Map<String,Long> = synchronized(pending) {
        val now=System.currentTimeMillis()
        pending.values.removeAll { it<=now }
        pending.entries.take(32).associate { it.key to it.value }.also { batch ->
            batch.keys.forEach(pending::remove)
            if(pending.isNotEmpty()) signal.trySend(Unit)
        }
    }
}

internal class PushRelay(private val app:SubmarineApp) {
    private val config=PushFirebaseConfig.forPackage(app.packageName)
    private val repo get()=app.repository
    val standard=runCatching { codec.decodeFromString<RelayDescriptor>(BuildConfig.STANDARD_PUSH_RELAY) }.getOrNull()
    val supported= !BuildConfig.GROUP_BOT && config!=null && runCatching {
        @Suppress("DEPRECATION")
        app.packageManager.getApplicationInfo("com.google.android.gms",0).enabled
    }.getOrDefault(false)
    private val api=config?.let(::RelayApi)
    private val prefs=app.getSharedPreferences("push-wake-route",Context.MODE_PRIVATE)
    private val files by lazy { EncryptedFiles(app) }
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val lock=Mutex()
    private var stored:PushSettingsRecord?=null
    private val authCache=mutableMapOf<String,PushAuth>()
    private val state=MutableStateFlow(RelayUiState(firebase=when {
        config==null || BuildConfig.GROUP_BOT -> FirebaseStage.UNCONFIGURED
        !supported -> FirebaseStage.NO_PLAY_SERVICES
        else -> FirebaseStage.OFF
    }))
    val status=state.asStateFlow()
    private val wakes=PushLane(capacity=128,ttl=65_000)
    private val calls=PushLane(capacity=16,ttl=14_000)
    private val refresh=Channel<Boolean>(capacity=Channel.CONFLATED)
    private val received=android.util.LruCache<String,Long>(128)
    private val peers=android.util.LruCache<String,Pair<String,Long>>(512)
    @Volatile private var nextMaintenance=0L
    @Volatile private var nextNetworkAttempt=0L
    private var lastRegistrationAt=0L
    private var lastRegistrationDevice:String?=null
    private var lastTokenConflictDevice:String?=null
    private var registrationRetry:Job?=null

    private fun read():PushSettingsRecord {
        stored?.let { return it }
        return (if(files.exists("push-relay-v2")) codec.decodeFromString<PushSettingsRecord>(files.read("push-relay-v2").decodeToString())
            else PushSettingsRecord()).also { stored=it }
    }
    private fun save(record:PushSettingsRecord) {
        files.write("push-relay-v2",codec.encodeToString(PushSettingsRecord.serializer(),record).toByteArray())
        stored=record
        val active=record.active?.takeIf { it.registered && !record.paused }
        prefs.edit().putString("device",active?.device).putString("relay",active?.descriptor?.relayId)
            .putBoolean("firebase-active",record.active!=null && !record.paused).putLong("deadline",active?.until ?: 0L).apply {
                if(active!=null) putBoolean("advertised",true)
            }.apply()
    }
    private fun messaging():FirebaseMessaging {
        val firebase=checkNotNull(config)
        synchronized(PushRelay::class.java) {
            if(FirebaseApp.getApps(app).none { it.name==FirebaseApp.DEFAULT_APP_NAME }) {
                val options=FirebaseOptions.Builder().setApplicationId(firebase.app).setProjectId(firebase.project)
                    .setGcmSenderId(firebase.sender).setApiKey(firebase.key).build()
                FirebaseApp.initializeApp(app,options)
            }
        }
        return FirebaseMessaging.getInstance()
    }
    private fun status(session:PushSession?,stage:RelayStage) {
        synchronized(received) {
            val paused=session!=null && read().paused
            val confirmed=!paused && session?.registered==true && prefs.getString("received-on-device",null)==session.device
            state.update { it.copy(enabled=session!=null && !paused,stage=stage,
                fingerprint=session?.descriptor?.fingerprint().orEmpty(),receivedPush=confirmed) }
        }
    }

    private suspend fun firebaseToken():String {
        state.update { it.copy(firebase=FirebaseStage.CHECKING) }
        try {
            val token=withTimeout(10_000) { messaging().token.result() }
            check(token.isNotBlank())
            state.update { it.copy(firebase=FirebaseStage.TOKEN_READY) }
            return token
        } catch(e:TimeoutCancellationException) {
            state.update { it.copy(firebase=FirebaseStage.UNAVAILABLE) }
            throw e
        } catch(e:CancellationException) {
            state.update { it.copy(firebase=FirebaseStage.OFF) }
            throw e
        } catch(e:Exception) {
            state.update { it.copy(firebase=FirebaseStage.UNAVAILABLE) }
            throw e
        }
    }
    private fun classify(error:Exception)=when(error) {
        is RelayHttpError -> if(error.code==401 || error.code==403) RelayStage.AUTH_FAILED else RelayStage.OFFLINE
        is IllegalArgumentException -> RelayStage.INCOMPATIBLE
        else -> RelayStage.OFFLINE
    }

    fun start() {
        if(!supported) return
        // A cold FCM launch needs the selected FirebaseApp before the service handles its intent.
        if(prefs.getBoolean("firebase-active",false) && !app.profileSession.signedOut.value) runCatching { messaging() }
        scope.launch {
            repo.ready.first { it }
            scheduleMaintenance()
            for(force in refresh) maintain(force)
        }
        scope.launch { sendLane(wakes,"wake",250) }
        scope.launch { sendLane(calls,"call",0) }
        scope.launch {
            repo.ready.first { it }
            repo.state.map { current ->
                pushGrants(current,repo.identity.id).toString() to pushDeviceStatistics(current)?.toString()
            }.distinctUntilChanged().collect {
                if(state.value.enabled) scheduleMaintenance(force=true)
            }
        }
    }
    fun scheduleMaintenance(force:Boolean=false) {
        if(supported && (force || System.currentTimeMillis()>=nextMaintenance)) refresh.trySend(force)
    }
    private fun scheduleRegistrationAfterCooldown(wait:Long) {
        if(registrationRetry?.isActive==true) return
        registrationRetry=scope.launch {
            delay(wait)
            scheduleMaintenance(force=true)
        }
    }
    fun published(recipient:String,call:Boolean) {
        if(!supported || !state.value.enabled || !recipient.isHex(64)) return
        val knownRelay=peers.get(recipient)?.takeIf { it.first.isNotEmpty() &&
            System.currentTimeMillis()-it.second<7*86400_000L }?.first
        if(knownRelay!=null && knownRelay!=capability()) return
        if(call) calls.offer(recipient) else wakes.offer(recipient)
    }

    fun capability():String? = if(supported) prefs.getString("relay","") else null
    fun advertisedCapability():String? = capability().takeIf { prefs.getBoolean("advertised",false) }

    fun observedCapability(peer:String,relay:String,issuedAt:Long) {
        if((relay.isNotEmpty() && !relay.isHex(32)) || issuedAt !in 1..System.currentTimeMillis()+300_000) return
        synchronized(peers) {
            if(issuedAt>(peers.get(peer)?.second ?: 0L)) peers.put(peer,relay to issuedAt)
        }
    }

    fun preview(raw:String,useStandard:Boolean):RelayTicket {
        val ticket=codec.decodeFromString<RelayTicket>(raw.trim())
        ticket.descriptor.validate(checkNotNull(config),app.packageName)
        require(ticket.device.isHex(64) && ticket.epoch.isHex(32) && ticket.until>System.currentTimeMillis())
        require(ticket.customToken.length in 32..8192 && ticket.customToken.matches(Regex("[A-Za-z0-9_.-]+")))
        require(!useStandard || ticket.descriptor==standard)
        return ticket
    }
    suspend fun submitPairing(approval:String) = withPairingSession { relay,session,token ->
        relay.submitPairing(session,token,approval)
    }
    suspend fun pairingReply():JSONObject? = withPairingSession(RelayApi::pairingReply)
    suspend fun hasPairingQueue():Boolean = withPairingSession { relay,session,token ->
        relay.heartbeat(session.descriptor,token)
    }
    suspend fun clearPairingReply() = withPairingSession(RelayApi::clearPairingReply)
    suspend fun enrollmentSummary():JSONObject? = withPairingSession(RelayApi::enrollmentSummary)

    private suspend fun <T> withPairingSession(action:(RelayApi,PushSession,String)->T):T =
        withContext(Dispatchers.IO) { lock.withLock {
            val active=checkNotNull(read().active)
            check(active.registered && active.profile==BuildConfig.PUSH_PAIRING_OPERATOR && active.descriptor==standard)
            action(checkNotNull(api),active,token(active).token)
        } }
    suspend fun enable(ticket:RelayTicket,requireUnused:Boolean=false) = withContext(Dispatchers.IO) { lock.withLock {
        if(!supported || !repo.ready.value || app.profileSession.signedOut.value) return@withLock
        val existing=read()
        if(requireUnused && existing.active!=null) return@withLock
        status(existing.active,RelayStage.CONNECTING)
        try {
            val relay=checkNotNull(api)
            val auth=relay.exchange(ticket)
            relay.heartbeat(ticket.descriptor,auth.token)
            authCache[ticket.device]=auth
            val session=PushSession(ticket.descriptor,ticket.device,ticket.epoch,repo.identity.id,auth.refresh,ticket.until)
            val old=listOfNotNull(existing.active?.takeIf { it.device!=session.device })
            save(PushSettingsRecord(session,(existing.revocations+old).distinctBy { it.device }.takeLast(8)))
            messaging().isAutoInitEnabled=true
            status(session,RelayStage.CONNECTING)
            nextMaintenance=0
            scheduleMaintenance(force=true)
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { status(read().active,classify(e)) }
    } }
    suspend fun pause() = withContext(Dispatchers.IO) { lock.withLock {
        val record=read()
        val session=record.active ?: return@withLock
        save(record.copy(paused=true))
        PushWakeJob.cancel(app)
        status(session,state.value.stage)
    } }
    suspend fun resume():Boolean = withContext(Dispatchers.IO) { lock.withLock {
        val record=read()
        val session=record.active?.takeIf { record.paused && it.profile==repo.identity.id } ?: return@withLock false
        if(session.until<=System.currentTimeMillis()) {
            save(record.copy(active=null,paused=false))
            status(null,RelayStage.OFF)
            return@withLock false
        }
        save(record.copy(paused=false))
        // A temporary authorization/network error must not discard a valid paused lease.
        status(session,RelayStage.CONNECTING)
        scheduleMaintenance(force=true)
        true
    } }
    suspend fun clearUnavailableRegistration()=withContext(Dispatchers.IO) { lock.withLock {
        val record=read()
        if(record.active!=null && state.value.stage==RelayStage.AUTH_FAILED) {
            save(record.copy(active=null,paused=false))
            status(null,RelayStage.OFF)
        }
    } }
    suspend fun disable() = withContext(Dispatchers.IO) { lock.withLock {
        if(!supported) return@withLock
        val old=read()
        save(PushSettingsRecord(null,(old.revocations+listOfNotNull(old.active)).distinctBy { it.device }.takeLast(8)))
        PushWakeJob.cancel(app)
        state.update { it.copy(firebase=FirebaseStage.OFF) }
        status(null,if(read().revocations.isEmpty()) RelayStage.OFF else RelayStage.REVOKE_PENDING)
        runCatching { messaging().isAutoInitEnabled=false }
        // Deleting the local registration also prevents deliveries while the relay is unreachable.
        try { withTimeout(5500) { messaging().deleteToken().result() } }
        catch(_:TimeoutCancellationException) { }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { }
        scheduleMaintenance(force=true)
    } }
    fun endSession() {
        prefs.edit().remove("device").remove("relay").remove("deadline").putBoolean("firebase-active",false).apply()
        PushWakeJob.cancel(app)
        if(supported) scope.launch { disable() }
    }
    suspend fun check() = withContext(Dispatchers.IO) { lock.withLock {
        val session=read().active ?: return@withLock
        val relay=session.descriptor
        try { firebaseToken() }
        catch(_:TimeoutCancellationException) { }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { }
        try {
            relay.validate(checkNotNull(config),app.packageName)
            checkNotNull(api).heartbeat(relay,token(session).token)
            status(session,if(session.registered) RelayStage.REGISTERED else RelayStage.UNCONFIRMED)
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { status(session,classify(e)) }
    } }

    private fun token(session:PushSession):PushAuth {
        authCache[session.device]?.takeIf { it.until-System.currentTimeMillis()>90_000 }?.let { return it }
        return checkNotNull(api).refresh(session).also { auth ->
            authCache[session.device]=auth
            val record=read()
            if(auth.refresh!=session.refreshToken) save(record.copy(
                active=record.active?.let { if(it.device==session.device) it.copy(refreshToken=auth.refresh) else it },
                revocations=record.revocations.map { if(it.device==session.device) it.copy(refreshToken=auth.refresh) else it }))
        }
    }

    private suspend fun maintain(force:Boolean) = lock.withLock {
        val now=System.currentTimeMillis()
        if(!force && now<nextMaintenance) return@withLock
        nextMaintenance=now+120_000
        try {
            val relay=checkNotNull(api)
            val previous=read()
            val revoked=previous.revocations.filter { it.until>now && it.profile==repo.identity.id }.toMutableList()
            // Process at most one old relay per pass so a failed revoke cannot starve the active relay.
            if(revoked.isNotEmpty()) {
                val device=revoked.first()
                try {
                    val auth=token(device)
                    val oldStatus=relay.status(device,auth.token)
                    if(oldStatus?.optString("result")=="revoked") revoked.removeAt(0)
                    else relay.submit(device,auth.token,"register",pushRequest(device,repo.identity,"register","revoke",
                        JSONObject().put("profile",device.profile)))
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) { }
                if(revoked.isNotEmpty() && revoked.size>1) revoked.add(revoked.removeAt(0))
            }
            val latest=read()
            val pending=revoked.map { entry -> latest.revocations.find { it.device==entry.device } ?: entry }
            if(pending!=latest.revocations) save(latest.copy(revocations=pending))
            val active=read().active
            if(active==null) {
                state.update { it.copy(firebase=FirebaseStage.OFF) }
                status(null,if(pending.isEmpty()) RelayStage.OFF else RelayStage.REVOKE_PENDING)
                return@withLock
            }
            if(app.profileSession.signedOut.value || active.profile!=repo.identity.id) {
                prefs.edit().clear().apply()
                status(active,RelayStage.AUTH_FAILED)
                return@withLock
            }
            if(active.until<=now) {
                prefs.edit().clear().apply()
                status(active,RelayStage.AUTH_FAILED)
                return@withLock
            }
            if(!active.registered) status(active,RelayStage.CONNECTING)
            val fcmToken=firebaseToken()
            val settings=repo.state.value
            val grants=pushGrants(settings,active.profile)
            val statistics=pushDeviceStatistics(settings).takeIf { active.deviceStatisticsSupported }
            val key=digest("device-statistics-v1\n$fcmToken\n$grants\n${statistics ?: ""}".toByteArray())
            // FCM's initial onNewToken can schedule another pass while registration is in progress.
            if((!force || now-lastRegistrationAt<12_000) && active.registered &&
                active.until-now>6*86400_000L && active.registrationKey==key) {
                status(active,RelayStage.REGISTERED)
                return@withLock
            }
            val remainingCooldown=lastRegistrationAt+12_000-System.currentTimeMillis()
            if(lastRegistrationDevice==active.device && remainingCooldown>0) {
                scheduleRegistrationAfterCooldown(remainingCooldown)
                return@withLock
            }
            val auth=token(active)
            if(!active.registered) {
                val latestAck=relay.status(active,auth.token)
                if(latestAck?.optString("result")=="registered" && latestAck.getLong("until")>now) {
                    val recovered=active.copy(until=latestAck.getLong("until"),refreshToken=auth.refresh,registered=true,
                        deviceStatisticsSupported=latestAck.optBoolean("deviceStatistics"))
                    save(read().copy(active=recovered))
                    status(recovered,RelayStage.REGISTERED)
                    if(recovered.deviceStatisticsSupported) {
                        lastRegistrationAt=System.currentTimeMillis()
                        lastRegistrationDevice=recovered.device
                        scheduleRegistrationAfterCooldown(12_000)
                    }
                    return@withLock
                }
            }
            val body=JSONObject().put("profile",active.profile).put("spki",sprEncode(repo.identity.publicKeyBytes))
                .put("allow",grants).put("token",fcmToken)
            if(statistics!=null) body.put("statistics",statistics)
            val request=pushRequest(active,repo.identity,"register","register",body)
            relay.submit(active,auth.token,"register",request)
            status(active,RelayStage.CONNECTING)
            for(wait in listOf(900L,2200L,4200L)) {
                delay(wait)
                val ack=relay.status(active,auth.token) ?: continue
                if(ack.optString("request")!=request.id) continue
                if(ack.optString("result")=="conflict") {
                    // A renewed relay lease may still point at an FCM token attached to the old lease.
                    // Rotate the installation's token once, then register with the current lease.
                    if(!active.registered && lastTokenConflictDevice!=active.device) {
                        lastTokenConflictDevice=active.device
                        withTimeout(10_000) { messaging().deleteToken().result() }
                        scheduleRegistrationAfterCooldown(12_000)
                    }
                    status(active,RelayStage.UNCONFIRMED)
                    return@withLock
                }
                require(ack.optString("result")=="registered" && ack.getLong("until")>now)
                val registered=active.copy(until=ack.getLong("until"),refreshToken=auth.refresh,registered=true,
                    registrationKey=key,deviceStatisticsSupported=ack.optBoolean("deviceStatistics"))
                save(read().copy(active=registered))
                lastRegistrationAt=System.currentTimeMillis()
                lastRegistrationDevice=registered.device
                lastTokenConflictDevice=null
                status(registered,RelayStage.REGISTERED)
                if(!active.deviceStatisticsSupported && registered.deviceStatisticsSupported && settings.sharePushDeviceStatistics) {
                    scheduleRegistrationAfterCooldown(12_000)
                }
                return@withLock
            }
            status(active,RelayStage.UNCONFIRMED)
        } catch(_:TimeoutCancellationException) { status(read().active,RelayStage.OFFLINE) }
        catch(e:CancellationException) { throw e }
        catch(e:Exception) { status(runCatching { read().active }.getOrNull(),classify(e)) }
    }

    private suspend fun sendLane(lane:PushLane,kind:String,debounce:Long) {
        for(unit in lane.signal) {
            if(debounce>0) delay(debounce)
            val targets=lane.drain()
            if(targets.isEmpty()) continue
            for(attempt in 0..1) {
                try {
                    lock.withLock {
                        val now=System.currentTimeMillis()
                        val session=read().active?.takeIf { it.registered && it.until>now && it.profile==repo.identity.id } ?: return@withLock
                        if(now<nextNetworkAttempt || app.profileSession.signedOut.value) return@withLock
                        val recipients=targets.filter { (peer,expiry) -> peer!=session.profile && expiry>now }.keys.toList()
                        if(recipients.isNotEmpty()) {
                            val body=JSONObject().put("profile",session.profile).put("targets",JSONArray(recipients))
                            val signed=pushRequest(session,repo.identity,kind,kind,body)
                            checkNotNull(api).submit(session,token(session).token,kind,signed)
                        }
                    }
                    break
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    if(e is RelayHttpError && (e.code==401 || e.code==403)) {
                        if(attempt==1) break
                        delay(if(kind=="call") 5500 else 3600)
                    } else {
                        nextNetworkAttempt=System.currentTimeMillis()+20_000
                        break
                    }
                }
            }
            if(debounce>0) delay(3000)
        }
    }

    fun acceptsWake():Boolean = supported && !app.profileSession.signedOut.value &&
        prefs.getLong("deadline",0L)>System.currentTimeMillis() && prefs.getString("device",null)!=null

    suspend fun checkMessagesFromPush() { app.disk.syncFromPush() }

    fun receive(message:RemoteMessage) {
        if(!acceptsWake()) return
        val data=message.data
        val device=prefs.getString("device",null) ?: return
        val now=System.currentTimeMillis()
        if(data["spr_v"]!="2" || data["device"]!=device || data["relay"]!=prefs.getString("relay",null)) return
        val event=data["event_id"]?.takeIf { it.isHex(32) } ?: return
        val kind=data["kind"]?.takeIf { it=="call" || it=="wake" || it=="test" || it=="info" } ?: return
        val expiry=data["expires"]?.toLongOrNull()?.takeIf { it in now+1..now+125_000 } ?: return
        synchronized(received) {
            if((received.get(event) ?: 0)>now || prefs.getString("device",null)!=device) return
            if(kind=="info") {
                if(PushWakeJob.enqueueInfo(app,expiry)) received.put(event,expiry)
                return
            }
            if(kind=="test" || PushWakeJob.enqueue(app,kind=="call",message.priority==RemoteMessage.PRIORITY_HIGH,expiry)) {
                received.put(event,expiry)
                if(kind=="test") showTestNotification()
                if(prefs.getString("received-on-device",null)!=device) {
                    prefs.edit().putString("received-on-device",device).apply()
                    state.update { if(it.enabled) it.copy(receivedPush=true) else it }
                }
            }
        }
    }

    suspend fun refreshDeviceStatisticsFromPush() {
        if(acceptsWake() && repo.state.value.sharePushDeviceStatistics) withContext(Dispatchers.IO) { maintain(force=true) }
    }

    private fun showTestNotification() {
        val manager=app.getSystemService(NotificationManager::class.java)
        if(!manager.areNotificationsEnabled()) return
        val channel="push-test"
        manager.createNotificationChannel(NotificationChannel(channel,app.getString(R.string.push_test_title),
            NotificationManager.IMPORTANCE_DEFAULT))
        val notification=android.app.Notification.Builder(app,channel)
            .setSmallIcon(R.drawable.ic_notification_submarine)
            .setContentTitle(app.getString(R.string.push_test_title))
            .setContentText(app.getString(R.string.push_test_received))
            .setAutoCancel(true)
            .setTimeoutAfter(5*60_000L)
            .build()
        runCatching { manager.notify(channel,1,notification) }
    }
}

private fun pushDeviceStatistics(state:VaultState):JSONObject? {
    if(!state.sharePushDeviceStatistics) return null
    fun clean(value:String,length:Int)=value.filterNot { Character.isISOControl(it) }.trim().take(length)
        .trimEnd { it.isHighSurrogate() }
    return JSONObject().put("name",clean(state.name,80)).put("model",clean(Build.MODEL.orEmpty(),64))
}

internal fun pushGrants(state:VaultState,self:String):JSONObject {
    val contacts=state.peers.asSequence().map { it.id }.filter { it!=self && it.isHex(64) }.toList()
    val groups=state.groups.asSequence().filter { !it.invited && !it.closed && self in it.members }
        .flatMap { it.members.asSequence() }.filter { it!=self && it.isHex(64) }
    val wake=(contacts.asSequence()+groups).distinct().take(100).sorted().toList()
    val call=if(state.callsEnabled) contacts.distinct().take(100).sorted() else emptyList()
    return JSONObject().put("wake",JSONArray(wake)).put("call",JSONArray(call))
}

private suspend fun <T> com.google.android.gms.tasks.Task<T>.result():T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if(task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("Firebase task"))
    }
}
