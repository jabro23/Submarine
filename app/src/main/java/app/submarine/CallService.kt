package app.submarine

import android.app.*
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

/** Started only from a visible, microphone-authorized call action. */
class CallService : Service() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var observer: Job? = null
    override fun onDestroy() { scope.cancel(); BackgroundConnection.releaseTransportIfUnused(application as SubmarineApp); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        val app = application as SubmarineApp
        if(intent?.action == "end") { if (app.calls.state.value?.id == intent.data?.lastPathSegment && intent.data != null) app.calls.end(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("calls","Звонки",NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val callId = app.calls.state.value?.id.orEmpty()
        val end = PendingIntent.getService(this,1,Intent(this,CallService::class.java).setAction("end").setData(android.net.Uri.Builder().scheme("submarine-call").authority("end").appendPath(callId).build()),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun notification(visible: Boolean) = NotificationCompat.Builder(this,"calls").setSmallIcon(R.drawable.ic_notification_submarine).setContentTitle("Submarine · голосовой вызов").setContentText(if(visible) "Разговор открыт в приложении" else "Нажмите, чтобы вернуться к звонку").setContentIntent(open).setOngoing(true).setSilent(true).setOnlyAlertOnce(true).apply { if(!visible) addAction(0,"Завершить",end) }.build()
        startForeground(2001,notification(BackgroundConnection.visible))
        observer?.cancel()
        observer = scope.launch { BackgroundConnection.visibleState.collect { getSystemService(NotificationManager::class.java).notify(2001,notification(it)) } }
        app.transport.start()
        return START_NOT_STICKY
    }
}
