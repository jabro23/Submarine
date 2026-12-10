package app.submarine

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.submarine.core.TrainReminderSettings
import app.submarine.core.codec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

@Serializable internal data class TrackedTrain(val id:String,val profile:String,val title:String,val route:String,
    val departure:Long,val settings:TrainReminderSettings,val handled:Set<Int> = emptySet()) {
    fun warningAt(minutes:Int)=departure-minutes*60_000L
    fun due(now:Long)=settings.minutes.filterTo(linkedSetOf()) { it !in handled && warningAt(it)<=now }
    fun nextEvent()=settings.minutes.asSequence().filterNot { it in handled }.map(::warningAt).minOrNull() ?: departure
    fun applySettings(value:TrainReminderSettings,now:Long)=copy(settings=value,
        handled=handled+value.minutes.filter { warningAt(it)<now })
}

internal object TrainReminders {
    private const val COUNTDOWN_CHANNEL="train-countdown"
    private const val COUNTDOWN_ID=7331
    private const val WARNING_ID=7332
    private const val TICK="app.submarine.TRAIN_REMINDER_TICK"
    private const val CANCEL="app.submarine.TRAIN_REMINDER_CANCEL"
    private const val TAG_PREFIX="train-departure/"
    private val serializer=ListSerializer(TrackedTrain.serializer())
    private val current=MutableStateFlow<List<TrackedTrain>>(emptyList())
    val active=current.asStateFlow()
    private val next=MutableStateFlow<Long?>(null)
    val nextEvent=next.asStateFlow()

    private fun storage(context:Context)=context.getSharedPreferences("train-departures",Context.MODE_PRIVATE)
    private fun read(context:Context)=runCatching {
        codec.decodeFromString(serializer,storage(context).getString("entries",null) ?: "[]")
    }.getOrDefault(emptyList())
    private fun write(context:Context,entries:List<TrackedTrain>) {
        check(storage(context).edit().putString("entries",codec.encodeToString(serializer,entries)).commit())
    }
    private fun notifications(context:Context)=context.getSystemService(NotificationManager::class.java)
    private fun tag(train:TrackedTrain)=TAG_PREFIX+train.id
    private fun service(context:Context)=Intent(context,TrainReminderService::class.java)

    fun canNotify(context:Context):Boolean =
        (context.applicationContext as? SubmarineApp)?.profileSession?.signedOut?.value!=true &&
            (Build.VERSION.SDK_INT<33 || ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED) &&
            notifications(context).areNotificationsEnabled() &&
            notifications(context).getNotificationChannel(COUNTDOWN_CHANNEL)?.importance!=NotificationManager.IMPORTANCE_NONE

    fun hasExactPermission(context:Context)=Build.VERSION.SDK_INT<31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    @Synchronized fun track(context:Context,train:TrackedTrain):Boolean {
        val now=System.currentTimeMillis()
        if(train.departure<=now || !canNotify(context)) return false
        val records=read(context)
        if(records.any { it.id==train.id }) return true
        write(context,records+train.applySettings(train.settings,now))
        refresh(context,startService=true)
        return true
    }

    @Synchronized fun cancel(context:Context,id:String) {
        val records=read(context)
        val train=records.firstOrNull { it.id==id } ?: return
        write(context,records.filterNot { it.id==id })
        notifications(context).cancel(tag(train),WARNING_ID)
        refresh(context)
    }

    @Synchronized fun updateSettings(context:Context,profile:String,settings:TrainReminderSettings) {
        val records=read(context)
        val now=System.currentTimeMillis()
        val updated=records.map { if(it.profile==profile && it.settings!=settings) it.applySettings(settings,now) else it }
        if(updated!=records) {
            write(context,updated)
            refresh(context)
        }
    }

    @Synchronized fun refresh(context:Context,startService:Boolean=false) {
        val previous=read(context)
        val now=System.currentTimeMillis()
        val manager=notifications(context)
        val allowed=canNotify(context)
        val warnings=mutableListOf<TrackedTrain>()
        val records=previous.filter { it.departure>now }.map { train ->
            val due=train.due(now)
            if(due.isEmpty()) train else {
                if(allowed) warnings+=train
                train.copy(handled=train.handled+due)
            }
        }.sortedBy { it.departure }
        if(records!=previous) write(context,records)
        current.value=records
        next.value=records.minOfOrNull { it.nextEvent() }
        schedule(context,next.value)

        val secondaryTags=if(allowed) records.drop(1).mapTo(hashSetOf(),::tag) else emptySet()
        manager.activeNotifications.filter { it.id==COUNTDOWN_ID && it.tag?.startsWith(TAG_PREFIX)==true && it.tag !in secondaryTags }
            .forEach { manager.cancel(it.tag,COUNTDOWN_ID) }
        if(records.isEmpty() || !allowed) {
            context.stopService(service(context))
            manager.cancel(COUNTDOWN_ID)
            return
        }
        registerCountdownChannel(manager,context)
        post(manager,null,COUNTDOWN_ID,countdown(context,records.first(),now))
        records.drop(1).forEach { post(manager,tag(it),COUNTDOWN_ID,countdown(context,it,now)) }
        warnings.forEach { warn(context,manager,it,now) }
        if(startService) runCatching { ContextCompat.startForegroundService(context,service(context)) }
    }

    @Synchronized fun foregroundNotice(context:Context):Pair<Int,Notification>? {
        val now=System.currentTimeMillis()
        val train=current.value.firstOrNull { it.departure>now } ?: return null
        if(!canNotify(context)) return null
        registerCountdownChannel(notifications(context),context)
        return COUNTDOWN_ID to countdown(context,train,now)
    }

    private fun schedule(context:Context,whenMillis:Long?) {
        val alarms=context.getSystemService(AlarmManager::class.java)
        val pending=PendingIntent.getBroadcast(context,0,Intent(context,TrainReminderReceiver::class.java).setAction(TICK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if(whenMillis==null) {
            alarms.cancel(pending)
            return
        }
        if(hasExactPermission(context)) try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,whenMillis,pending)
            return
        } catch(_:SecurityException) { }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,whenMillis,pending)
    }

    private fun registerCountdownChannel(manager:NotificationManager,context:Context) {
        manager.createNotificationChannel(NotificationChannel(COUNTDOWN_CHANNEL,context.getString(R.string.train_countdown_channel),
            NotificationManager.IMPORTANCE_LOW).apply { setSound(null,null); setShowBadge(false) })
    }

    private fun open(context:Context)=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java)
        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun countdown(context:Context,train:TrackedTrain,now:Long):Notification {
        val cancel=PendingIntent.getBroadcast(context,0,Intent(context,TrainReminderReceiver::class.java).setAction(CANCEL)
            .setData(Uri.parse("submarine://train-reminder/${train.id}")),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context,COUNTDOWN_CHANNEL).setSmallIcon(LauncherIcons.notificationIcon(context))
            .setContentTitle(train.title).setContentText(train.route).setContentIntent(open(context))
            .setOngoing(true).setOnlyAlertOnce(true).setWhen(train.departure).setShowWhen(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setUsesChronometer(true).setChronometerCountDown(true).setTimeoutAfter((train.departure-now).coerceAtLeast(1L))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setDeleteIntent(cancel)
            .addAction(0,context.getString(R.string.train_stop_countdown),cancel)
            .addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing",true) }).build()
    }

    private fun warn(context:Context,manager:NotificationManager,train:TrackedTrain,now:Long) {
        val settings=train.settings
        val sound=settings.sound
        val vibration=settings.vibration
        val mode=(if(sound) 1 else 0)+(if(vibration) 2 else 0)
        val channel="train-departure-alert-$mode"
        val label=when(mode) {
            1 -> R.string.train_warning_sound
            2 -> R.string.train_warning_vibration
            3 -> R.string.train_warning_sound_and_vibration
            else -> R.string.train_warning_silent
        }
        manager.createNotificationChannel(NotificationChannel(channel,context.getString(label),NotificationManager.IMPORTANCE_DEFAULT).apply {
            if(sound) setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION).build()) else setSound(null,null)
            enableVibration(vibration)
        })
        val remaining=((train.departure-now+59_999L)/60_000L).toInt().coerceAtLeast(1)
        val notification=NotificationCompat.Builder(context,channel).setSmallIcon(LauncherIcons.notificationIcon(context))
            .setContentTitle(context.getString(R.string.train_departure_in_minutes,remaining)).setContentText(train.title+" · "+train.route)
            .setContentIntent(open(context)).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true).setTimeoutAfter(minOf(45_000L,train.departure-now)).build()
        post(manager,tag(train),WARNING_ID,notification)
    }

    private fun post(manager:NotificationManager,tag:String?,id:Int,notification:Notification) {
        try { manager.notify(tag,id,notification) } catch(_:SecurityException) { }
    }

    internal fun handle(context:Context,intent:Intent) {
        if(intent.action==CANCEL) intent.data?.lastPathSegment?.let { cancel(context,it) }
        else refresh(context,startService=intent.action!=TICK)
    }
}

class TrainReminderReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val pending=goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { TrainReminders.handle(context.applicationContext,intent) } finally { pending.finish() }
        }
    }
}

class TrainReminderService:Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var countdown:Job?=null

    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        TrainReminders.refresh(this)
        val (id,notification)=TrainReminders.foregroundNotice(this) ?: run { stopSelf(startId); return START_NOT_STICKY }
        if(Build.VERSION.SDK_INT>=34) startForeground(id,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(id,notification)
        countdown?.cancel()
        countdown=scope.launch {
            TrainReminders.nextEvent.collectLatest { at ->
                if(at==null) return@collectLatest
                delay((at-System.currentTimeMillis()).coerceAtLeast(1L))
                kotlinx.coroutines.withContext(Dispatchers.IO) { TrainReminders.refresh(this@TrainReminderService) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
