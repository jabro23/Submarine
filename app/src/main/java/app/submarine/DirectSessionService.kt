package app.submarine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.transformLatest
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeDirectSessionService(app:SubmarineApp) {
    val transport=app.transport
    val connected=combine(transport.links,transport.yggdrasil.activePeers,
        app.repository.state.map { it.chatIdlePolicy.normalized().closedMinutes }.distinctUntilChanged()) { links,overlay,idleMinutes ->
        val direct=links.values.filter { it.connected && it.internetDetails?.relayed!=true }
        if(overlay.isNotEmpty() || direct.any { it.lastLanActivity==0L }) Long.MAX_VALUE
        else direct.maxOfOrNull { it.lastLanActivity+idleMinutes*60_000L } ?: 0L
    }.distinctUntilChanged().transformLatest { until ->
        val remaining=until-SystemClock.elapsedRealtime()
        emit(remaining>0)
        if(remaining>0 && until!=Long.MAX_VALUE) {
            delay(remaining)
            emit(false)
        }
    }
    combine(connected,BackgroundConnection.visibleState,BackgroundConnection.active,app.profileSession.signedOut) {
        direct,visible,backgroundEnabled,signedOut ->
        (direct && !backgroundEnabled && !signedOut) to visible
    }.distinctUntilChanged().collect { (needed,visible) ->
        val intent=Intent(app,DirectSessionService::class.java)
        if(!needed) {
            if(BackgroundConnection.directServiceActive.value) app.stopService(intent)
        } else if(visible && !BackgroundConnection.directServiceActive.value) {
            try { ContextCompat.startForegroundService(app,intent) }
            catch(_:IllegalStateException) { /* Android allows another attempt when the activity resumes. */ }
            catch(_:SecurityException) { /* Foreground execution is unavailable on this device. */ }
        }
    }
}

class DirectSessionService:Service() {
    override fun onBind(intent:Intent?)=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val app=application as SubmarineApp
        val channel="active-direct-session"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel,"Прямое соединение",NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open=PendingIntent.getActivity(this,3105,Intent(this,MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification=NotificationCompat.Builder(this,channel)
            .setSmallIcon(LauncherIcons.notificationIcon(this))
            .setContentTitle("Прямое соединение Submarine")
            .setContentText("Связь поддерживается при выключенном экране")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE).build()
        try {
            if(Build.VERSION.SDK_INT>=34) startForeground(3105,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(3105,notification)
            BackgroundConnection.directServiceActive.value=true
        } catch(_:RuntimeException) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if(app.profileSession.signedOut.value || BackgroundConnection.active.value ||
            (app.transport.links.value.values.none { it.connected && it.internetDetails?.relayed!=true } &&
                app.transport.yggdrasil.activePeers.value.isEmpty())) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        BackgroundConnection.directServiceActive.value=false
        BackgroundConnection.releaseTransportIfUnused(application as SubmarineApp)
        super.onDestroy()
    }
}
