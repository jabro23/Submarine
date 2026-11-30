package app.submarine

import android.app.Application
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.File

class SubmarineApp : Application() {
    val appLock by lazy { app.submarine.data.AppLock(this) }
    val repository by lazy { Repository(this) }
    val transport by lazy { DirectTransport(repository) }
    val disk by lazy { app.submarine.net.DiskTransport(this,repository,transport) }
    val incomingCalls by lazy { IncomingCalls(this) }
    val vkTurn by lazy { app.submarine.net.VkTurn(this) }
    val calls by lazy { app.submarine.net.CallController(this,repository,transport) }
    var launchSlogan = "На связи даже на глубине"
        private set
    override fun onCreate() {
        super.onCreate()
        val slogans=listOf("На связи даже на глубине", "Ближе, чем кажется", "Твой голос сквозь океан", "Связь с теми, кто важен", "На одной волне", "Разговоры с глубиной")
        val preferences=getSharedPreferences("launch-slogan", MODE_PRIVATE)
        val index=preferences.getInt("next",0).mod(slogans.size)
        launchSlogan=slogans[index]
        preferences.edit().putInt("next",(index+1)%slogans.size).apply()
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(app.submarine.ui.AudioNotice.visibilityObserver)
        Diagnostics.load(this)
        appLock.start()
        transport.disk = disk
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
            repository.state.collect { MessageNotifications.update(this@SubmarineApp,repository) }
        }
    }
}
