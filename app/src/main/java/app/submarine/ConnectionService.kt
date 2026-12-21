package app.submarine

import android.app.*
import app.submarine.net.CallPhase
import app.submarine.net.ServiceReachability
import app.submarine.net.NetworkStatus
import app.submarine.net.permitsDirectOn
import app.submarine.net.directReadinessOn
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

object BackgroundConnection {
    val active = MutableStateFlow(false)
    val status = MutableStateFlow("Фоновая связь остановлена")
    val visibleState = MutableStateFlow(false)
    internal val draining=MutableStateFlow(false)
    internal val directServiceActive=MutableStateFlow(false)
    internal val reachability=MutableStateFlow(NetworkStatus())
    private val reachabilityRefresh=MutableSharedFlow<Unit>(extraBufferCapacity=1)
    @Volatile private var connectivity:ConnectivityManager?=null
    internal val directRestricted=reachability.map { !it.permitsDirectOn(connectivity?.activeNetwork) }.distinctUntilChanged()
    internal fun directReadinessNow()=reachability.value.directReadinessOn(connectivity?.activeNetwork)
    internal fun directRestrictedNow()=directReadinessNow()!=true
    internal fun recheckDirectAccess() {
        reachabilityRefresh.tryEmit(Unit)
    }
    internal fun monitorReachability(context:Context,scope:CoroutineScope) {
        connectivity=context.getSystemService(ConnectivityManager::class.java)
        scope.launch {
            ServiceReachability(context).states(
                refresh=reachabilityRefresh,
                onNetworkChanged={ generation ->
                    reachability.update { current ->
                        if(generation>current.generation) NetworkStatus(generation=generation) else current
                    }
                }
            ).collect { status ->
                reachability.update { current ->
                    if(status.generation>=current.generation && status.network==connectivity?.activeNetwork) status else current
                }
            }
        }
    }
    var visible: Boolean
        get() = visibleState.value
        set(value) { visibleState.value = value }
    fun enabled(context: Context) = !BuildConfig.GROUP_BOT &&
        (context.applicationContext as? SubmarineApp)?.profileSession?.signedOut?.value!=true &&
        context.getSharedPreferences("background-connection",Context.MODE_PRIVATE).getBoolean("enabled",false)
    fun setEnabled(context: Context,value: Boolean) {
        if(value) DiskSyncJob.setEconomy(context,null)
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
        if(!visible && !draining.value && (!(active.value || directServiceActive.value) || directRestrictedNow()) && !callRequiresTransport(app.calls.state.value?.phase)) {
            app.transport.stop(preserveDirectResume=true)
        }
    }

    internal fun callRequiresTransport(phase:CallPhase?):Boolean =
        phase!=null && phase!=CallPhase.ENDED
}

/** Persistent reception/signaling for a messenger whose pull-only transport has no push service. */
class ConnectionService: Service() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var connection: Job? = null
    private lateinit var notice: NotificationCompat.Builder
    private var lastNetworkStatus: String? = null
    private var lastNoticeIcon=0
    private var restrictedNetwork: Network? = null
    private var diskAvailable = false
    private var nextDiskCheck = 0L
    private var diskCheck: Job? = null
    private lateinit var connectivity: ConnectivityManager
    private val networkCallback = object: ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scope.launch {
                updateNetworkStatus()
                if(BackgroundConnection.active.value) (application as SubmarineApp).disk.networkChanged()
            }
        }
        override fun onLost(network: Network) { scope.launch { updateNetworkStatus() } }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { scope.launch { updateNetworkStatus() } }
    }
    override fun onCreate() {
        super.onCreate()
        connectivity = getSystemService(ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(networkCallback)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(intent?.action == "stop") { BackgroundConnection.setEnabled(this,false); stopSelf(); return START_NOT_STICKY }
        if(!BackgroundConnection.enabled(this)) { stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        val channel="background-connection-no-badge"
        manager.createNotificationChannel(NotificationChannel(channel,"Фоновая связь",NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null,null)
            enableVibration(false)
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(this,3102,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this,3103,Intent(this,ConnectionService::class.java).setAction("stop"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        lastNoticeIcon=LauncherIcons.notificationIcon(this)
        notice = NotificationCompat.Builder(this,channel).setSmallIcon(lastNoticeIcon).setGroup("submarine-background").setCategory(NotificationCompat.CATEGORY_SERVICE).setContentTitle("Submarine · в фоне").setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setSilent(true).addAction(0,"Выключить",stop)
        lastNetworkStatus = networkStatus()
        val notification = notice.setContentText(lastNetworkStatus).build()
        try {
            if(Build.VERSION.SDK_INT >= 34) startForeground(3102,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(3102,notification)
        } catch(_: Exception) { BackgroundConnection.active.value = false; BackgroundConnection.status.value = "Не удалось запустить фоновую связь. Проверьте ограничения Android."; stopSelf(); return START_NOT_STICKY }
        BackgroundConnection.active.value = true; BackgroundConnection.status.value = "Фоновая работа · ${lastNetworkStatus.orEmpty()}"
        updateNetworkStatus()
        if(connection?.isActive != true) connection = scope.launch {
            val app = application as SubmarineApp
            app.repository.ready.first { it }
            launch {
                combine(BackgroundConnection.visibleState,BackgroundConnection.directRestricted,BackgroundConnection.draining,
                    app.calls.state.map { BackgroundConnection.callRequiresTransport(it?.phase) }.distinctUntilChanged()) { visible,restricted,draining,inCall ->
                    restricted && !visible && !inCall && !draining
                }.distinctUntilChanged().collectLatest { onlyDisk ->
                    if(!onlyDisk) app.transport.start()
                    else {
                        app.transport.stop(preserveDirectResume=true)
                        var nextFullSync=SystemClock.elapsedRealtime()+60_000L
                        while(isActive) {
                            val now=SystemClock.elapsedRealtime()
                            withTimeoutOrNull(7_500L) { app.disk.pollRecentCalls() }
                            if(now>=nextFullSync) {
                                withTimeoutOrNull(8_000L) { app.disk.syncOnce() }
                                nextFullSync=now+60_000L
                            }
                            val interval=app.repository.state.value.backgroundPollSeconds.coerceIn(10,15)*1000L
                            delay((now+interval-SystemClock.elapsedRealtime()).coerceAtLeast(1_000L))
                        }
                    }
                }
            }
            launch { LauncherIcons.changes.collect { updateNetworkNotice() } }
            while(isActive) { delay(120_000); updateNetworkStatus() }
        }
        return START_STICKY
    }
    private fun networkStatus(): String {
        val network = connectivity.activeNetwork
        val capabilities = connectivity.getNetworkCapabilities(network)
        return when {
            capabilities == null -> "Нет подключения к сети"
            network == restrictedNetwork && diskAvailable -> "Яндекс Диск доступен"
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> "Сеть требует входа"
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "Интернет доступен"
            else -> "Сеть подключена, доступ в интернет не подтверждён"
        }
    }

    private fun updateNetworkNotice() {
        if(!BackgroundConnection.active.value) return
        val network = networkStatus()
        val icon=LauncherIcons.notificationIcon(this)
        if(network != lastNetworkStatus || icon!=lastNoticeIcon) {
            lastNetworkStatus = network
            lastNoticeIcon=icon
            BackgroundConnection.status.value = "Фоновая работа · $network"
            getSystemService(NotificationManager::class.java).notify(3102,notice.setSmallIcon(icon).setContentText(network).build())
        }
    }

    private fun updateNetworkStatus() {
        if(!BackgroundConnection.active.value || !::notice.isInitialized) return
        val network = connectivity.activeNetwork
        val capabilities = connectivity.getNetworkCapabilities(network)
        val limited = network.takeIf { capabilities != null && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        if(limited != restrictedNetwork) {
            diskCheck?.cancel()
            diskCheck = null
            restrictedNetwork = limited
            diskAvailable = false
            nextDiskCheck = 0L
        }
        val now = SystemClock.elapsedRealtime()
        if(limited != null && now >= nextDiskCheck && diskCheck?.isActive != true) {
            nextDiskCheck = now + 120_000L
            diskCheck = scope.launch {
                diskAvailable = ServiceReachability(this@ConnectionService).diskAvailable(limited)
                updateNetworkNotice()
            }
        }
        updateNetworkNotice()
    }
    override fun onDestroy() {
        scope.cancel(); runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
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

