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
    val appLock by lazy { app.submarine.data.AppLock(this) }
    val repository by lazy { Repository(this) }
    val transport by lazy { DirectTransport(repository) }
    val disk by lazy { app.submarine.net.DiskTransport(this,repository,transport) }
    val incomingCalls by lazy { IncomingCalls(this) }
    val vkTurn by lazy { app.submarine.net.VkTurn(this) }
    val calls by lazy { app.submarine.net.CallController(this,repository,transport) }
    internal val push by lazy { PushClient(this) }
    internal var connectionUptime by mutableStateOf(ConnectionUptime())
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
        Diagnostics.load(this)
        appLock.start()
        androidx.core.content.ContextCompat.registerReceiver(this,object:android.content.BroadcastReceiver() {
            override fun onReceive(context:android.content.Context,intent:android.content.Intent) {
                if(repository.ready.value) MessageNotifications.update(this@SubmarineApp,repository)
            }
        },android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
        },androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        transport.disk = disk
        calls
        if(BuildConfig.PUSH_CONFIGURED) {
            PushPlatform.initialize(this)
            push.start()
        }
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
            if(repository.state.value.cacheDecryptedAttachments) delay(5_000)
            val policy=repository.state.value
            try { repository.attachmentCache.prune(policy.attachmentCacheRetentionHours,policy.cacheDecryptedAttachments) }
            catch(e: CancellationException) { throw e }
            catch(_: Exception) { Diagnostics.warning { "attachment cache cleanup failed" } }
            repository.state.map { it.attachmentCacheRetentionHours }.distinctUntilChanged().collect { hours ->
                try { AttachmentCacheJob.schedule(this@SubmarineApp,hours) }
                catch(_: Exception) { Diagnostics.warning { "attachment cache schedule failed" } }
            }
        }
    }
}
