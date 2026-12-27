package app.submarine

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.submarine.net.ConnectionUptime
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import java.io.File

class SubmarineApp : Application() {
    internal val publicFilePublisher by lazy { PublicFilePublisher(this) }
    val appLock by lazy { app.submarine.data.AppLock(this) }
    val repository by lazy { Repository(this) }
    val transport by lazy { DirectTransport(repository) }
    val disk by lazy { app.submarine.net.DiskTransport(this,repository,transport) }
    val incomingCalls by lazy { IncomingCalls(this) }
    val vkTurn by lazy { app.submarine.net.VkTurn(this) }
    val calls by lazy { app.submarine.net.CallController(this,repository,transport) }
    internal val floatingCall by lazy { FloatingCall(this) }
    internal val profileSession by lazy { app.submarine.data.ProfileSession(this) }
    internal val pushRelay by lazy { app.submarine.push.PushRelay(this) }
    internal val pushPairing by lazy { app.submarine.push.PushPairing(this) }
    private val groupJoinNotifications by lazy { PublicGroupJoinNotifications(this) }
    internal val publicGroupJoin by lazy {
        app.submarine.net.PublicGroupJoinClient(repository,notify=groupJoinNotifications::update).also {
            it.notifyContacts=groupJoinNotifications::updateContacts
            it.canAutoApprove={ !MessageNotifications.protected(this) }
        }
    }
    private val incomingScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    internal val diskSignInBlocked=kotlinx.coroutines.flow.MutableStateFlow(false)
    internal val pendingIncoming=app.submarine.core.PendingIncomingMessages(incomingScope)
    internal var connectionUptime by mutableStateOf(ConnectionUptime())
    internal var connectionBezelResetAt by mutableStateOf<Long?>(null)

    internal fun signOutOfProfile() {
        if(profileSession.signedOut.value) return
        profileSession.setSignedOut(true)
        pushRelay.endSession()
        appLock.lockNow()
        calls.end()
        calls.dismiss()
        app.submarine.ui.SharedAudio.close()
        BackgroundConnection.visible=false
        BackgroundConnection.active.value=false
        stopService(android.content.Intent(this,ConnectionService::class.java))
        stopService(android.content.Intent(this,DirectSessionService::class.java))
        transport.stop()
        DiskSyncJob.pause(this)
        MessageNotifications.resetPostedState()
        MessageNotifications.updateBadge(this,clear=true)
        getSystemService(android.app.NotificationManager::class.java).cancelAll()
        incomingScope.launch(Dispatchers.IO) { TrainReminders.refresh(this@SubmarineApp) }
    }

    internal fun resumeProfile() {
        if(!profileSession.signedOut.value) return
        appLock.lockNow()
        profileSession.setSignedOut(false)
        BackgroundConnection.visible=true
        BackgroundConnection.start(this)
        DiskSyncJob.schedule(this)
        if(repository.ready.value) MessageNotifications.update(this,repository,refresh=true)
        incomingScope.launch(Dispatchers.IO) { TrainReminders.refresh(this@SubmarineApp,startService=true) }
    }
    override fun onCreate() {
        super.onCreate()
        if(BuildConfig.GROUP_BOT) {
            getSystemService(android.app.job.JobScheduler::class.java).cancelAll()
            appLock.start()
            CoroutineScope(SupervisorJob()+Dispatchers.IO).launch {
                repository.load()
                if(repository.ready.value && repository.state.value.internetMessages) repository.internetMessages(false)
                disk.restoreStatus()
            }
            return
        }
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(app.submarine.ui.AudioNotice.visibilityObserver)
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object:androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(owner:androidx.lifecycle.LifecycleOwner) {
                incomingScope.launch(Dispatchers.IO) { TrainReminders.refresh(this@SubmarineApp,startService=true) }
            }
        })
        Diagnostics.load(this)
        BackgroundConnection.monitorReachability(this, incomingScope)
        incomingScope.launch { observeDirectSessionService(this@SubmarineApp) }
        appLock.start()
        incomingScope.launch {
            repository.ready.first { it }
            publicFilePublisher.reconcile()
        }
        incomingScope.launch {
            repository.ready.first { it }
            try { repository.recoverTrimmedGroupHistory() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                Diagnostics.warning { "Group history repair delayed: ${e.javaClass.simpleName}" }
            }
        }
        pushRelay.start()
        pushPairing.start()
        incomingScope.launch {
            repository.ready.first { it }
            publicGroupJoin.restoreReviews()
            launch { appLock.state.collect { publicGroupJoin.restoreReviews() } }
            launch {
                combine(repository.state,profileSession.signedOut) { state,signedOut ->
                    !signedOut && state.invitationHosting?.let {
                        it.token.isNotBlank() && it.lastRenewalAttempt>0 && !it.webVerified
                    }==true
                }.distinctUntilChanged().collect(groupJoinNotifications::updateHostingSession)
            }
            combine(BackgroundConnection.visibleState,BackgroundConnection.active,profileSession.signedOut) { visible,active,signedOut ->
                !signedOut && (visible || active)
            }.distinctUntilChanged().collectLatest { shouldPoll ->
                if(shouldPoll) while(isActive) {
                    try { publicGroupJoin.refresh() }
                    catch(e:CancellationException) { throw e }
                    catch(_:Exception) { /* The next poll retries temporary errors. */ }
                    try { publicGroupJoin.refreshContacts() }
                    catch(e:CancellationException) { throw e }
                    catch(_:Exception) { /* The next poll retries temporary errors. */ }
                    try { publicGroupJoin.refreshHosting() }
                    catch(e:CancellationException) { throw e }
                    catch(_:Exception) { /* The account screen exposes errors on manual verification. */ }
                    delay(20_000)
                }
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(this,object:android.content.BroadcastReceiver() {
            override fun onReceive(context:android.content.Context,intent:android.content.Intent) {
                if(repository.ready.value) MessageNotifications.update(this@SubmarineApp,repository)
            }
        },android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
        },androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        transport.disk = disk
        incomingScope.launch { repository.state.collect(pendingIncoming::received) }
        incomingScope.launch { app.submarine.widget.MacroWidgetState.observe(this@SubmarineApp) }
        calls
        CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate).launch {
            repository.state.map { it.callsEnabled }.distinctUntilChanged().collect { enabled ->
                if(!enabled) calls.end()
            }
        }
        CoroutineScope(SupervisorJob()+Dispatchers.Main).launch {
            kotlinx.coroutines.flow.combine(calls.state,BackgroundConnection.visibleState,appLock.state) { call,_,_ -> call }
                .collect { incomingCalls.update(it) }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Exports are temporary plaintext copies explicitly requested by the user.
            File(cacheDir,"exports").listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            repository.load()
            disk.restoreStatus()
            DiskSyncJob.schedule(this@SubmarineApp)
            launch {
                val account=app.submarine.net.YandexAccount(this@SubmarineApp)
                BackgroundConnection.visibleState.collect {
                    try { account.isSignedIn() }
                    catch(e:CancellationException) { throw e }
                    catch(_:Exception) { Diagnostics.warning { "Could not read Disk authorization state" } }
                }
            }
            launch {
                combine(repository.state,disk.uploaded,profileSession.signedOut,
                    app.submarine.net.YandexAccount.reauthenticationRequired) { state,uploaded,signedOut,required ->
                    required && !signedOut && state.hasUnsentDiskMessages(uploaded,repository.identity.id)
                }.distinctUntilChanged().collect { needed ->
                    diskSignInBlocked.value=needed
                    updateDiskSignInNotification(this@SubmarineApp,needed)
                }
            }
            combine(repository.state,appLock.state,BackgroundConnection.visibleState) { _,_,_ -> Unit }.collectLatest {
                while(isActive) {
                    MessageNotifications.update(this@SubmarineApp,repository)
                    val now=System.currentTimeMillis()
                    val deadline=repository.state.value.conversationAlerts.values
                        .map { it.mutedUntil }.filter { it>now }.minOrNull() ?: break
                    delay((deadline-now).coerceAtLeast(1L))
                }
            }
        }
        CoroutineScope(SupervisorJob()+Dispatchers.IO).launch {
            repository.ready.first { it }
            appLock.state.first { it.ready }
            launch {
                appLock.state.map { it.enabled }.distinctUntilChanged().collect { protected ->
                    if(protected) {
                        try { repository.attachmentCache.clearOriginals() }
                        catch(e:CancellationException) { throw e }
                        catch(_:Exception) { Diagnostics.warning { "Protected attachment cache cleanup failed" } }
                    }
                }
            }
            val policy=repository.state.value
            try { repository.attachmentCache.prune(policy.attachmentCacheRetentionHours,repository.persistentOriginalsAllowed(),policy.attachmentStoragePolicy.preserveGifCache) }
            catch(e: CancellationException) { throw e }
            catch(_: Exception) { Diagnostics.warning { "attachment cache cleanup failed" } }
            repository.state.map { it.attachmentCacheRetentionHours }.distinctUntilChanged().collect { hours ->
                try { AttachmentCacheJob.schedule(this@SubmarineApp,hours) }
                catch(_: Exception) { Diagnostics.warning { "attachment cache schedule failed" } }
            }
        }
    }
}
