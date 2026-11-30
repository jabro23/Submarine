package app.submarine

import android.app.*
import app.submarine.net.CallPhase
import android.content.*
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

object BackgroundConnection {
    val active = MutableStateFlow(false)
    val status = MutableStateFlow("Фоновая связь остановлена")
    val visibleState = MutableStateFlow(false)
    var visible: Boolean
        get() = visibleState.value
        set(value) { visibleState.value = value }
    fun enabled(context: Context) = context.getSharedPreferences("background-connection",Context.MODE_PRIVATE).getBoolean("enabled",true)
    fun setEnabled(context: Context,value: Boolean) {
        context.getSharedPreferences("background-connection",Context.MODE_PRIVATE).edit().putBoolean("enabled",value).apply()
        if(value) start(context) else {
            active.value = false; status.value = "Фоновая связь выключена"
            context.stopService(Intent(context,ConnectionService::class.java))
            releaseTransportIfUnused(context.applicationContext as SubmarineApp)
        }
    }
    fun start(context: Context) {
        if(!enabled(context) || active.value) return
        active.value = true; status.value = "Запускаем фоновую связь…"
        try { ContextCompat.startForegroundService(context,Intent(context,ConnectionService::class.java)) }
        catch(_: Exception) { active.value = false; status.value = "Android не разрешил фоновую связь. Откройте приложение и разрешите работу без ограничений батареи." }
    }
    fun releaseTransportIfUnused(app: SubmarineApp) {
        if(!visible && !active.value && app.calls.state.value?.phase !in listOf(CallPhase.ACTIVE,CallPhase.OUTGOING,CallPhase.CONNECTING,CallPhase.INCOMING,CallPhase.PERMISSION)) app.transport.stop()
    }
}

/** Persistent reception/signaling for a messenger whose pull-only transport has no push service. */
class ConnectionService: Service() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var connection: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var connectivity: ConnectivityManager
    private val networkCallback = object: ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { scope.launch { updateWakeLock() } }
        override fun onLost(network: Network) { scope.launch { updateWakeLock() } }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { scope.launch { updateWakeLock() } }
    }
    override fun onCreate() {
        super.onCreate()
        connectivity = getSystemService(ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(networkCallback)
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Submarine:message-reception").apply { setReferenceCounted(false) }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(intent?.action == "stop") { BackgroundConnection.setEnabled(this,false); stopSelf(); return START_NOT_STICKY }
        if(!BackgroundConnection.enabled(this)) { stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("background-connection","Фоновая связь",NotificationManager.IMPORTANCE_LOW).apply { setSound(null,null); enableVibration(false) })
        val open = PendingIntent.getActivity(this,3102,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this,3103,Intent(this,ConnectionService::class.java).setAction("stop"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this,"background-connection").setSmallIcon(R.drawable.ic_notification_submarine).setGroup("submarine-background").setCategory(NotificationCompat.CATEGORY_SERVICE).setContentTitle("На связи").setContentText("Сообщения и звонки").setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true).addAction(0,"Выключить",stop).build()
        try {
            if(Build.VERSION.SDK_INT >= 34) startForeground(3102,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(3102,notification)
        } catch(_: Exception) { BackgroundConnection.active.value = false; BackgroundConnection.status.value = "Не удалось запустить фоновую связь. Проверьте ограничения Android."; stopSelf(); return START_NOT_STICKY }
        BackgroundConnection.active.value = true; BackgroundConnection.status.value = "Фоновая связь работает"
        if(connection?.isActive != true) connection = scope.launch {
            val app = application as SubmarineApp
            app.repository.ready.first { it }
            app.transport.start()
            launch { app.repository.state.collect { updateWakeLock() } }
            while(isActive) { updateWakeLock(); delay(120_000) }
        }
        return START_STICKY
    }
    private fun updateWakeLock() {
        if(!BackgroundConnection.active.value) return
        val state = (application as SubmarineApp).repository.state.value
        val connected = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        // No busy wake lock while offline, unconfigured, or without contacts.
        val needed = connected && state.diskUrl.isNotEmpty() && state.peers.isNotEmpty()
        if(needed) wakeLock?.acquire(300_000L) else wakeLock?.let { if(it.isHeld) it.release() }
    }
    override fun onDestroy() {
        scope.cancel(); runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        wakeLock?.let { if(it.isHeld) it.release() }
        BackgroundConnection.active.value = false
        BackgroundConnection.status.value = if(BackgroundConnection.enabled(this)) "Фоновая связь остановлена системой; откройте приложение для возобновления" else "Фоновая связь выключена"
        BackgroundConnection.releaseTransportIfUnused(application as SubmarineApp)
        super.onDestroy()
    }
}
class ConnectionBootReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action in listOf(Intent.ACTION_BOOT_COMPLETED,Intent.ACTION_MY_PACKAGE_REPLACED)) BackgroundConnection.start(context)
    }
}

