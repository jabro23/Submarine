package app.submarine

import android.app.*
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

/** Finish an existing exchange, without waiting indefinitely for an offline recipient. */
class MessageDrainService:Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    private var lock:PowerManager.WakeLock?=null
    override fun onBind(intent:Intent?)=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val app=application as SubmarineApp
        try {
            val channel="message-transfer"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel,"Передача сообщений",NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            val notification=NotificationCompat.Builder(this,channel)
                .setSmallIcon(LauncherIcons.notificationIcon(this)).setContentTitle("Submarine")
                .setContentText("Завершаем обмен сообщениями…").setOnlyAlertOnce(true).setOngoing(true).setSilent(true)
                .setContentIntent(PendingIntent.getActivity(this,3157,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE))
                .build()
            startForeground(3157,notification)
            if(lock==null) {
                lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Submarine:exchange")
                lock?.acquire(95_000L)
                scope.launch {
                    withTimeoutOrNull(90_000L) {
                        var idle=0
                        while(!app.profileSession.signedOut.value && !BackgroundConnection.visible && idle<4) {
                            delay(500)
                            idle=if(app.disk.needsDrain()) 0 else idle+1
                        }
                    }
                    stopSelf()
                }
            }
        } catch(_:RuntimeException) { stopSelf() }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId:Int,fgsType:Int) { stopSelf() }

    override fun onDestroy() {
        scope.cancel()
        lock?.let { if(it.isHeld) it.release() }
        BackgroundConnection.draining.value=false
        BackgroundConnection.releaseTransportIfUnused(application as SubmarineApp)
        super.onDestroy()
    }

    companion object {
        fun retain(app:SubmarineApp) {
            if(app.profileSession.signedOut.value || !app.repository.ready.value ||
                (app.repository.state.value.diskUrl.isBlank() && app.disk.directInTransit.value.isEmpty()) ||
                !app.disk.needsDrain() || !BackgroundConnection.draining.compareAndSet(false,true)) return
            try { ContextCompat.startForegroundService(app,Intent(app,MessageDrainService::class.java)) }
            catch(_:RuntimeException) { BackgroundConnection.draining.value=false }
        }
    }
}
