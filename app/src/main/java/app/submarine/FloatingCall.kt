package app.submarine

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import app.submarine.core.callDuration
import app.submarine.net.CallPhase
import app.submarine.net.CallState
import app.submarine.ui.CallTexture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

internal const val OPEN_FLOATING_CALL = "app.submarine.action.OPEN_FLOATING_CALL"
internal const val FLOATING_CALL_TRANSITION_MS = 220L

/** Owns the system window for the current call; the call service owns the connection. */
internal class FloatingCall(private val app: SubmarineApp) {
    private val hiddenCall = MutableStateFlow<String?>(null)
    val hiddenCallId = hiddenCall.asStateFlow()
    private var window: CallWindow? = null
    private var expanding = false
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val overlayContext by lazy {
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val context = app.createDisplayContext(display)
        if (Build.VERSION.SDK_INT >= 30) context.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        else context
    }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            val videoDuration=app.repository.state.map { it.showFloatingVideoDuration }.distinctUntilChanged()
            combine(app.calls.state, app.appLock.state, app.profileSession.signedOut, videoDuration) { call, lock, signedOut, _ ->
                Triple(call, lock.ready && !lock.locked && !lock.covered, signedOut)
            }.collect { (call, unlocked, signedOut) ->
                if (signedOut || call?.id != hiddenCall.value) restoreInApp()
                else if (call?.phase == CallPhase.ENDED) removeWindow()
                else if (call != null) window?.show(call, unlocked && !keyguard.isKeyguardLocked, power.isInteractive)
            }
        }
        ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val call = app.calls.state.value ?: return
                if (hiddenCall.value != call.id || call.phase == CallPhase.ENDED) return
                if (intent.action == Intent.ACTION_SCREEN_OFF) app.calls.stopCamera()
                val lock = app.appLock.state.value
                window?.show(app.calls.state.value ?: return, lock.ready && !lock.locked && !lock.covered &&
                    !keyguard.isKeyguardLocked, power.isInteractive)
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun minimize(callId: String): Boolean {
        val call = app.calls.state.value?.takeIf { it.id == callId && it.phase == CallPhase.ACTIVE } ?: return false
        val lock = app.appLock.state.value
        if (!lock.ready || lock.locked || lock.covered || !Settings.canDrawOverlays(app)) return false
        if (hiddenCall.value == callId) return window != null
        val host = CallWindow(overlayContext, app, ::expand, ::restoreInApp)
        if (!host.attach(call)) return false
        window = host
        hiddenCall.value = callId
        app.calls.keepCameraForFloatingCall(callId)
        return true
    }

    fun onAppResumed() {
        if (window != null && !Settings.canDrawOverlays(app)) restoreInApp()
    }

    fun onOpenIntent() {
        if (!expanding) restoreInApp()
    }

    fun restoreInApp() {
        expanding = false
        removeWindow()
        hiddenCall.value = null
    }

    private fun removeWindow() {
        val old = window
        window = null
        old?.remove()
    }

    private fun expand() {
        val host = window ?: return
        if (expanding) return
        expanding = true
        if (!BackgroundConnection.visible) {
            try {
                app.startActivity(Intent(app, MainActivity::class.java).setAction(OPEN_FLOATING_CALL)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (_: RuntimeException) {
                expanding = false
                return
            }
        }
        host.animate().alpha(0f).scaleX(1.09f).scaleY(1.09f)
            .setDuration(FLOATING_CALL_TRANSITION_MS).withEndAction {
                if (window !== host) return@withEndAction
                if (BackgroundConnection.visible) restoreInApp()
            }.start()
        host.postDelayed({
            if (window === host && expanding) {
                if (BackgroundConnection.visible) restoreInApp()
                else {
                    expanding = false
                    host.animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(FLOATING_CALL_TRANSITION_MS).start()
                }
            }
        }, 850L)
    }
}

private class CallWindow(
    context: Context,
    private val app: SubmarineApp,
    private val open: () -> Unit,
    private val onWindowLost: () -> Unit
) : FrameLayout(context) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val params = WindowManager.LayoutParams(
        0, 0, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_SECURE, PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 30) {
            fitInsetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            setFitInsetsIgnoringVisibility(true)
        }
    }
    private val backgroundShape = GradientDrawable()
    private val videoHost = FrameLayout(context)
    private val fallbackName = TextView(context).apply {
        gravity = Gravity.CENTER
        setPadding(dp(10), 0, dp(10), 0)
        setTextColor(Color.WHITE)
        textSize = 17f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val handset = ImageView(context).apply {
        setImageResource(R.drawable.ic_floating_call)
        setColorFilter(Color.WHITE)
    }
    private val timer = Chronometer(context).apply {
        setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = 15f
        setOnChronometerTickListener { clock ->
            val seconds = ((SystemClock.elapsedRealtime() - clock.base) / 1000).coerceAtLeast(0)
            this@CallWindow.contentDescription = context.getString(R.string.call_floating_expand, callDuration(seconds))
        }
    }
    private val badge = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        addView(handset, LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(8) })
        addView(timer)
    }
    private var texture: CallTexture? = null
    private var videoSource: app.submarine.net.CallVideo? = null
    private var frameObserver: Job? = null
    private var videoMode = false
    private var videoAspect = 4f / 3f
    private var videoEdge = 188f
    private val windowAspect get() = videoAspect.coerceIn(.5f,2.4f)
    private var moved = false
    private var resized = false
    private var lastSpan = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var startX = 0f
    private var startY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        elevation = dp(6).toFloat()
        background = backgroundShape
        clipToOutline = true
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        videoHost.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        badge.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        videoHost.addView(fallbackName, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(videoHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(badge, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun attach(call: CallState): Boolean {
        timer.base = call.connectedAt.takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
        show(call, unlocked = true, screenOn = true)
        val room = availableSize()
        params.x = (room.x - params.width - dp(14)).coerceAtLeast(0)
        params.y = dp(16).coerceAtMost((room.y - params.height).coerceAtLeast(0))
        alpha = 0f
        scaleX = .86f
        scaleY = .86f
        return try {
            manager.addView(this, params)
            if (badge.visibility == VISIBLE) timer.start()
            animate().alpha(1f).scaleX(1f).scaleY(1f).setInterpolator(DecelerateInterpolator())
                .setDuration(FLOATING_CALL_TRANSITION_MS).start()
            true
        } catch (_: RuntimeException) {
            remove()
            false
        }
    }

    fun show(call: CallState, unlocked: Boolean, screenOn: Boolean) {
        visibility = if (screenOn) VISIBLE else INVISIBLE
        val media = app.calls.video?.takeIf { call.remoteVideo && unlocked && screenOn }
        val sourceChanged = videoSource !== media
        if (sourceChanged) {
            clearVideo()
            videoSource = media
            if (media != null) {
                videoAspect = frameAspect(media.remote.frameSize.value)
                texture = CallTexture(context, media.egl.eglBaseContext, media.remote).also {
                    videoHost.addView(it, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                }
                frameObserver = CoroutineScope(Dispatchers.Main.immediate).launch {
                    media.remote.frameSize.collect { size ->
                        val aspect = frameAspect(size)
                        if (videoAspect != aspect) {
                            videoAspect = aspect
                            sizeWindow()
                            place()
                        }
                    }
                }
            }
        }
        val showVideo = unlocked && screenOn && (call.localVideo || call.remoteVideo)
        fallbackName.visibility = if (media == null) VISIBLE else GONE
        fallbackName.text = if (showVideo && media == null)
            call.continuingWith?.name ?: app.calls.contacts.find { it.id == call.peer }?.displayName
                ?: context.getString(R.string.call_floating_video)
        else ""
        val showDuration = !showVideo || app.repository.state.value.showFloatingVideoDuration
        badge.visibility = if (showDuration) VISIBLE else GONE
        if (showDuration) {
            if (isAttachedToWindow) timer.start()
        } else {
            timer.stop()
            contentDescription = context.getString(R.string.call_floating_expand_without_time)
        }
        if (videoMode == showVideo && params.width > 0 && !sourceChanged) return
        videoMode = showVideo
        videoHost.visibility = if (showVideo) VISIBLE else GONE
        badge.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, if (showVideo) dp(31) else LayoutParams.MATCH_PARENT, Gravity.BOTTOM)
        badge.setBackgroundColor(if (showVideo) 0xBB122632.toInt() else Color.TRANSPARENT)
        backgroundShape.cornerRadius = dp(if (showVideo) 18 else 28).toFloat()
        backgroundShape.setColor(if (showVideo) 0xFF132630.toInt() else 0xFF244554.toInt())
        backgroundShape.setStroke(dp(1), 0xFF527582.toInt())
        sizeWindow()
        place()
    }

    private fun frameAspect(size: Size?): Float = size?.let { it.width.toFloat() / it.height } ?: (4f / 3f)

    private fun clearVideo() {
        frameObserver?.cancel()
        frameObserver = null
        texture?.let { it.close(); videoHost.removeView(it) }
        texture = null
        videoSource = null
        videoAspect = 4f / 3f
    }

    fun remove() {
        animate().withEndAction(null).cancel()
        timer.stop()
        clearVideo()
        if (isAttachedToWindow) runCatching { manager.removeViewImmediate(this) }
    }

    override fun onDetachedFromWindow() {
        timer.stop()
        clearVideo()
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        post { sizeWindow(); place() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                lastX = startX
                lastY = startY
                moved = false
                resized = false
                lastSpan = 0f
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                resized = true
                if (videoMode && event.pointerCount == 2) lastSpan = span(event)
            }
            MotionEvent.ACTION_POINTER_UP -> lastSpan = 0f
            MotionEvent.ACTION_MOVE -> if (videoMode && event.pointerCount == 2 && lastSpan > 0f) {
                val distance = span(event)
                if (distance > slop && kotlin.math.abs(distance - lastSpan) >= 2f) {
                    resize(distance / lastSpan,(event.getX(0) + event.getX(1)) / 2,(event.getY(0) + event.getY(1)) / 2)
                    lastSpan = distance
                }
            } else if (!resized) {
                val x = event.rawX
                val y = event.rawY
                if (!moved && hypot(x - startX, y - startY) > slop) moved = true
                if (moved) {
                    params.x += (x - lastX).roundToInt()
                    params.y += (y - lastY).roundToInt()
                    place()
                    lastX = x
                    lastY = y
                }
            }
            MotionEvent.ACTION_UP -> if (!moved && !resized) performClick()
        }
        return true
    }

    private fun span(event: MotionEvent): Float = hypot(event.getX(0) - event.getX(1),event.getY(0) - event.getY(1))

    private fun resize(scale: Float, focusX: Float, focusY: Float) {
        val room = availableSize()
        val maxEdge = maxVideoEdge(room) / resources.displayMetrics.density
        val newEdge = (videoEdge * scale).coerceIn(108f,maxEdge.coerceIn(108f,340f))
        if (newEdge == videoEdge) return
        val fractionX = (focusX / width.coerceAtLeast(1)).coerceIn(0f,1f)
        val fractionY = (focusY / height.coerceAtLeast(1)).coerceIn(0f,1f)
        videoEdge = newEdge
        sizeWindow()
        params.x += (focusX - fractionX * params.width).roundToInt()
        params.y += (focusY - fractionY * params.height).roundToInt()
        place()
    }

    override fun performClick(): Boolean {
        super.performClick()
        open()
        return true
    }

    private fun sizeWindow() {
        val room = availableSize()
        if (videoMode) {
            val edge = minOf(dp(videoEdge.roundToInt()).toFloat(),maxVideoEdge(room))
            val aspect = windowAspect
            params.width = (edge * minOf(1f,aspect)).roundToInt().coerceIn(1,room.x)
            params.height = (edge * minOf(1f,1f/aspect)).roundToInt().coerceIn(1,room.y)
            handset.visibility = if (params.width >= dp(96)) VISIBLE else GONE
            texture?.let { feed ->
                // Fit wide or tall frames inside the window even when its aspect ratio is capped.
                val width = minOf(params.width,(params.height * videoAspect).roundToInt().coerceAtLeast(1))
                val height = minOf(params.height,(params.width / videoAspect).roundToInt().coerceAtLeast(1))
                val previous = feed.layoutParams as LayoutParams
                if (previous.width != width || previous.height != height || previous.gravity != Gravity.CENTER)
                    feed.layoutParams = LayoutParams(width,height,Gravity.CENTER)
            }
        } else {
            params.width = minOf(dp(113),room.x)
            params.height = minOf(dp(49),room.y)
            handset.visibility = VISIBLE
        }
    }

    private fun maxVideoEdge(room: Point): Float {
        val aspect = windowAspect
        return minOf(room.x / minOf(1f,aspect),room.y / minOf(1f,1f/aspect))
    }

    private fun place() {
        val room = availableSize()
        params.x = params.x.coerceIn(0, (room.x - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (room.y - params.height).coerceAtLeast(0))
        if (isAttachedToWindow) try {
            manager.updateViewLayout(this, params)
        } catch (_: RuntimeException) {
            onWindowLost()
        }
    }

    @Suppress("DEPRECATION")
    private fun availableSize(): Point = if (Build.VERSION.SDK_INT >= 30) {
        val metrics = manager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        Point((metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1),
            (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1))
    } else Point().also { manager.defaultDisplay.getSize(it) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}
