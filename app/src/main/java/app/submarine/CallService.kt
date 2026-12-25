package app.submarine

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

/** Started only from a visible, microphone-authorized call action. */
class CallService : Service() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var observer: Job? = null
    private val cameraMode: (String,Boolean)->Boolean = ::setCameraMode
    private var activeCallId: String? = null
    private var currentNotification: Notification? = null

    override fun onDestroy() {
        val app = application as SubmarineApp
        if(app.calls.floatingCameraMode === cameraMode) app.calls.floatingCameraMode = null
        scope.cancel()
        BackgroundConnection.releaseTransportIfUnused(app)
        super.onDestroy()
    }

    private fun setCameraMode(callId: String, enabled: Boolean): Boolean {
        if(activeCallId != callId) return false
        val notification = currentNotification ?: return false
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            (if(enabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        return try {
            if(android.os.Build.VERSION.SDK_INT>=29) startForeground(2001,notification,types) else startForeground(2001,notification)
            true
        } catch (_: RuntimeException) {
            Diagnostics.warning { "call camera foreground mode rejected" }
            false
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        val app = application as SubmarineApp
        if(intent?.action == "end") { if (app.calls.state.value?.id == intent.data?.lastPathSegment && intent.data != null) app.calls.end(); return START_NOT_STICKY }
        val callId=intent?.getStringExtra(EXTRA_CALL_ID)
        if(callId==null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("calls","Звонки",NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java).setAction(OPEN_FLOATING_CALL)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val end = PendingIntent.getService(this,1,Intent(this,CallService::class.java).setAction("end").setData(android.net.Uri.Builder().scheme("submarine-call").authority("end").appendPath(callId).build()),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun notification(visible: Boolean) = NotificationCompat.Builder(this,"calls").setSmallIcon(LauncherIcons.notificationIcon(this)).setContentTitle("Submarine · голосовой вызов").setContentText(if(visible) "Разговор открыт в приложении" else "Нажмите, чтобы вернуться к звонку").setContentIntent(open).setOngoing(true).setSilent(true).setOnlyAlertOnce(true).apply { if(!visible) addAction(0,"Завершить",end) }.build()
        val promoted=try {
            val initial = notification(BackgroundConnection.visible)
            if(android.os.Build.VERSION.SDK_INT>=29) startForeground(2001,initial,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(2001,initial)
            currentNotification = initial
            true
        } catch(e:RuntimeException) {
            Diagnostics.warning { "call foreground service rejected (${e.javaClass.simpleName})" }
            false
        }
        if(!app.calls.callServiceStarted(callId,promoted)) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        activeCallId = callId
        app.calls.floatingCameraMode = cameraMode
        observer?.cancel()
        observer = scope.launch { BackgroundConnection.visibleState.collect {
            val updated = notification(it)
            currentNotification = updated
            getSystemService(NotificationManager::class.java).notify(2001,updated)
        } }
        app.transport.start()
        return START_NOT_STICKY
    }

    companion object {
        internal const val EXTRA_CALL_ID="app.submarine.extra.CALL_ID"
    }
}
