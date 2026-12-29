package app.submarine

import android.app.*
import android.content.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.core.app.NotificationCompat
import app.submarine.core.CallLog
import app.submarine.net.CallPhase
import app.submarine.net.CallState

/** Separate high-priority call notification, with optional user-authorized overlay. */
class IncomingCalls(private val app: SubmarineApp) {
    private var alertedScreenFor: String? = null
    private var displayLock: android.os.PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    private fun wakeForIncomingCall(id: String) {
        if(alertedScreenFor == id) return
        releaseDisplayLock()
        alertedScreenFor = id
        val power = app.getSystemService(android.os.PowerManager::class.java)
        if(power.isInteractive && !AlertSettings.maxCallBrightness(app)) return
        // The overlay and notification can ring without any Activity window.
        runCatching {
            displayLock = power.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Submarine:IncomingDisplay"
            ).apply { setReferenceCounted(false); acquire(10_000L) }
        }
    }

    private fun releaseDisplayLock() {
        displayLock?.let { if(it.isHeld) runCatching { it.release() } }
        displayLock = null
        alertedScreenFor = null
    }

    private var ringtone: android.media.Ringtone? = null
    private var ringingId: String? = null
    private fun stopRinging() { ringtone?.stop(); ringtone = null; if(ringingId != null) app.getSystemService(android.os.Vibrator::class.java).cancel(); ringingId = null }
    private fun startRinging(id: String) {
        if(ringingId != id) {
                stopRinging(); ringingId = id
                if(AlertSettings.enabled(app,"call_sound")) runCatching {
                    ringtone = android.media.RingtoneManager.getRingtone(app,android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE)).apply { if(android.os.Build.VERSION.SDK_INT>=28) isLooping = true; play() }
                }
                if(AlertSettings.enabled(app,"call_vibration")) app.getSystemService(android.os.Vibrator::class.java).vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0,350,650),0))
            }
    }
    fun fullScreenEnabled() = app.getSharedPreferences("alerts",0).getBoolean("call_fullscreen",false)
    fun setFullScreenEnabled(value: Boolean) = setPresentationMode("call_fullscreen","call_overlay",value)
    private var overlay: View? = null
    private var overlayId: String? = null
    private var notifiedId: String? = null
    private var notifiedName: String? = null
    private var overlayName: String? = null
    private val windows = app.getSystemService(WindowManager::class.java)
    fun overlayEnabled(): Boolean {
        val preferences=app.getSharedPreferences("alerts",0)
        return preferences.getBoolean("call_overlay",Settings.canDrawOverlays(app) && !preferences.getBoolean("call_fullscreen",false))
    }
    fun setOverlayEnabled(value: Boolean) = setPresentationMode("call_overlay","call_fullscreen",value)
    private fun setPresentationMode(key: String,other: String,value: Boolean) {
        app.getSharedPreferences("alerts",0).edit().putBoolean(key,value).apply { if(value) putBoolean(other,false) }.apply()
        notifiedId = null
        update(app.calls.state.value)
    }
    init {
        // Earlier builds allowed both. Keep the overlay, matching the previous display priority.
        val preferences = app.getSharedPreferences("alerts",0)
        if(preferences.getBoolean("call_overlay",false) && preferences.getBoolean("call_fullscreen",false)) preferences.edit().putBoolean("call_fullscreen",false).apply()
    }
    private var answerGrant:Pair<String,String>?=null
    private fun answerToken(id:String):String {
        return answerGrant?.takeIf { it.first==id }?.second ?: java.util.UUID.randomUUID().toString().also { answerGrant=id to it }
    }
    internal fun takeAnswer(intent:Intent):String? {
        val grant=answerGrant ?: return null
        if(intent.getStringExtra("answerCall")!=grant.first || intent.getStringExtra("answerGrant")!=grant.second) return null
        answerGrant=null
        return grant.first
    }
    private fun activityIntent(call: CallState,answer: Boolean) = Intent(app,MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .setData(Uri.parse("submarine://call/${call.id}/${if(answer) "answer" else "open"}"))
        .apply { if(answer) { putExtra("answerCall",call.id); putExtra("answerGrant",answerToken(call.id)) } }
    internal fun postMissed(call:CallLog) {
        val policy=app.repository.state.value.conversationAlerts[call.peer]
        if(policy?.suppress(System.currentTimeMillis())==true) return
        val manager=app.getSystemService(NotificationManager::class.java)
        if(!manager.areNotificationsEnabled()) return
        val silent=policy?.silent==true || !AlertSettings.enabled(app,"call_sound")
        val channel=NotificationChannel(
            if(silent) "missed-calls-silent" else "missed-calls",
            app.getString(R.string.missed_call_channel),NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            if(silent) setSound(null,null)
        }
        manager.createNotificationChannel(channel)
        val stamp=DateUtils.formatDateTime(app,call.timestamp,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
        val open=Intent(app,MainActivity::class.java).setData(Uri.parse("submarine://missed/"+call.id))
            .putExtra("chat",call.peer).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val notification=NotificationCompat.Builder(app,channel.id)
            .setSmallIcon(LauncherIcons.notificationIcon(app))
            .setContentTitle(app.getString(R.string.missed_call_title)).setContentText(stamp)
            .setWhen(call.timestamp).setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(PendingIntent.getActivity(app,0,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setDeleteIntent(MessageNotifications.dismissal(app,"missed-call/"+call.id))
            .setAutoCancel(true).setOnlyAlertOnce(true).build()
        runCatching { manager.notify("missed-call/"+call.id,2005,notification) }
        MessageNotifications.updateBadge(app)
    }

    fun update(call: CallState?) {
        val manager = app.getSystemService(NotificationManager::class.java)
        if(call?.phase != CallPhase.INCOMING) { answerGrant=null; releaseDisplayLock(); manager.cancel(2002); notifiedId = null; stopRinging(); hideOverlay(); return }
        wakeForIncomingCall(call.id)
        val locked = !app.appLock.state.value.ready || app.appLock.state.value.let { it.enabled && it.locked }
        if(BackgroundConnection.visible && !locked) {
            manager.cancel(2002); notifiedId = null; hideOverlay()
            startRinging(call.id)
            return
        }
        val name = if(locked) "Submarine" else app.repository.state.value.peers.find { it.id == call.peer }?.displayName ?: "Собеседник"
        if(!BackgroundConnection.visible && overlayEnabled() && Settings.canDrawOverlays(app)) {
            if(overlayId != call.id || overlayName != name) showOverlay(call,name)
            if(overlay != null) {
                manager.cancel(2002); notifiedId = null
                startRinging(call.id)
                return
            }
        }
        // Keep the system notification as a fallback if overlay permission is missing or addView fails.
        stopRinging()
        if(notifiedId != call.id || notifiedName != name) {
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(app,2002,activityIntent(call,false),flags)
            val answer = PendingIntent.getActivity(app,2003,activityIntent(call,true),flags)
            val decline = PendingIntent.getBroadcast(app,2004,Intent(app,CallActionReceiver::class.java).setAction("decline").setData(Uri.parse("submarine://call/${call.id}/decline")).putExtra("callId",call.id),flags)
            val notification = NotificationCompat.Builder(app,AlertSettings.channel(app,true))
                .setSmallIcon(LauncherIcons.notificationIcon(app)).setContentTitle(name).setContentText(if(call.videoRequest) "Входящий видеовызов" else "Входящий звонок")
                .setStyle(NotificationCompat.BigTextStyle().bigText(if(call.videoRequest) "Входящий видеовызов" else "Входящий звонок"))
                .addAction(R.drawable.ic_notification_submarine,"Отклонить",decline)
                .addAction(R.drawable.ic_notification_submarine,"Ответить",answer)
                .setCategory(NotificationCompat.CATEGORY_CALL).setPriority(NotificationCompat.PRIORITY_MAX)
                .setGroup("submarine-incoming-${call.id}").setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
                .apply { if(fullScreenEnabled()) setFullScreenIntent(open,true) }.build()
            notification.flags = notification.flags or Notification.FLAG_INSISTENT
            runCatching { manager.notify(2002,notification); notifiedId = call.id; notifiedName = name }
        }
        if(BackgroundConnection.visible || !overlayEnabled() || !Settings.canDrawOverlays(app)) hideOverlay()
        else if(overlayId != call.id || overlayName != name) showOverlay(call,name)
    }
    private fun dp(value: Int) = (value*app.resources.displayMetrics.density).toInt()
    private fun background(color: Int,radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun showOverlay(call: CallState,name: String) {
        hideOverlay()
        val card = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20),dp(16),dp(20),dp(16))
            background = background(Color.rgb(19,46,58),24); elevation = dp(8).toFloat()
        }
        card.addView(TextView(app).apply { text = if(call.videoRequest) "Видеовызов · Submarine" else "Входящий звонок · Submarine"; textSize = 13f; setTextColor(Color.rgb(143,210,207)) })
        card.addView(TextView(app).apply { text = name; textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0,dp(6),0,dp(12)) })
        val actions = LinearLayout(app).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String,color: Int,action: ()->Unit): Button = Button(app).apply {
            text = label; isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE)
            background = background(color,22); setPadding(dp(8),0,dp(8),0)
            setOnClickListener { if(app.calls.state.value?.id == call.id && app.calls.state.value?.phase == CallPhase.INCOMING) action() }
        }
        actions.addView(button("Отклонить",Color.rgb(178,61,80)) { app.calls.end(); hideOverlay() },LinearLayout.LayoutParams(0,dp(48),1f).apply { marginEnd = dp(10) })
        actions.addView(button("Ответить",Color.rgb(29,128,111)) {
            // MainActivity performs acceptance only after AppLockGate has authenticated.
            runCatching { app.startActivity(activityIntent(call,true)) }; hideOverlay()
        },LinearLayout.LayoutParams(0,dp(48),1f))
        card.addView(actions)
        val holder = FrameLayout(app).apply { setPadding(dp(16),dp(8),dp(16),dp(12)); addView(card,FrameLayout.LayoutParams(-1,-2)) }
        val params = WindowManager.LayoutParams(-1,-2,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_SECURE,PixelFormat.TRANSLUCENT).apply {
            if(AlertSettings.maxCallBrightness(app)) screenBrightness = 1f
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(12); title = "Submarine — входящий звонок"
        }
        runCatching { windows.addView(holder,params); overlay = holder; overlayId = call.id; overlayName = name }
    }
    private fun hideOverlay() { overlay?.let { runCatching { windows.removeView(it) } }; overlay = null; overlayId = null }
}
class CallActionReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action != "decline") return
        val app = context.applicationContext as SubmarineApp
        val call = app.calls.state.value
        if(call != null && call.id == intent.getStringExtra("callId") && call.phase == CallPhase.INCOMING) app.calls.end()
    }
}



