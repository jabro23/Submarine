package app.submarine

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.net.CallController
import app.submarine.net.CallPhase
import app.submarine.net.CallState
import app.submarine.net.CallVideo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.VideoFrame

class CallFloatingWindowDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val app = instrumentation.targetContext.applicationContext as SubmarineApp

    @Test fun activeCallFloatsOverHomeAndRestoresWithoutChangingSession() {
        assertTrue("Grant overlay permission to the isolated test app", Settings.canDrawOverlays(app))
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        await("Test profile did not load") { app.repository.ready.value }
        if (!app.repository.state.value.profileComplete) runBlocking {
            app.repository.finishProfile("Floating call test", "", null)
        }
        val calls = app.calls
        val stateField = CallController::class.java.getDeclaredField("mutable").apply { isAccessible = true }
        val videoField = CallController::class.java.getDeclaredField("video").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = stateField.get(calls) as MutableStateFlow<CallState?>
        val call = CallState(newId(), "f".repeat(64), CallPhase.ACTIVE,
            connectedAt = SystemClock.elapsedRealtime() - 10_000L)
        val minimizeText = app.getString(R.string.call_floating_minimize)
        val voiceControls = app.getString(R.string.ui_turn_off_the_microphone)
        val expandPrefix = app.getString(R.string.call_floating_expand, "").trim()
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        val egl = EglBase.create()
        val video = CallVideo(app, egl, factory)
        val originalTimer=app.repository.state.value.showFloatingVideoDuration
        var activity: Activity? = null
        try {
            runBlocking { app.repository.showFloatingVideoDuration(true) }
            activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await { app.appLock.state.value.let { it.ready && !it.locked && !it.covered } }
            instrumentation.runOnMainSync { state.value = call }
            awaitNode(voiceControls)
            assertNull("Voice calls should not show a minimize button", findNode(minimizeText))
            home()
            await { !BackgroundConnection.visible && findNode(expandPrefix, true) != null }
            SystemClock.sleep(300)
            val chip = bounds(awaitNode(expandPrefix, startsWith = true))
            drag(chip)
            await("Dragging should move the system window") {
                findNode(expandPrefix, true)?.let { bounds(it).centerX() <= chip.centerX() - 30 } == true
            }
            val moved = bounds(awaitNode(expandPrefix, true))
            instrumentation.runOnMainSync { state.value = call.copy(phase = CallPhase.CONNECTING) }
            awaitNode(expandPrefix, true)
            instrumentation.runOnMainSync { state.value = call }
            assertEquals(call.id, state.value?.id)
            expand(expandPrefix)
            await("The floating timer should reopen the call from Home") { BackgroundConnection.visible && findNode(voiceControls) != null }
            assertEquals(call.connectedAt, state.value?.connectedAt)
            assertNull(app.floatingCall.hiddenCallId.value)

            home()
            await { !BackgroundConnection.visible && findNode(expandPrefix, true) != null }
            expand(expandPrefix)
            await { BackgroundConnection.visible && findNode(voiceControls) != null }

            instrumentation.runOnMainSync {
                videoField.set(calls, video)
                state.value = call.copy(remoteVideo = true, videoAvailable = true, rttMs = 132)
            }
            sendVideoFrame(video,90)
            val videoControls = app.getString(R.string.call_video_controls)
            awaitNode(videoControls)
            SystemClock.sleep(500)
            assertNull("Video calls should not show a minimize button",findNode(minimizeText))
            val initialPing = bounds(awaitNode("132 мс"))
            drag(initialPing,0f,150f)
            await("Dragging should move the ping without minimizing the call") {
                findNode("132 мс")?.let { bounds(it).centerY() > initialPing.centerY()+50 } == true &&
                    app.floatingCall.hiddenCallId.value == null
            }
            val draggedPing = bounds(awaitNode("132 мс"))
            drag(draggedPing,0f,-(draggedPing.centerY()-initialPing.centerY()).toFloat())
            await("The ping badge can return toward the top") {
                findNode("132 мс")?.let { bounds(it).centerY() < draggedPing.centerY()-50 } == true
            }
            val ping = bounds(awaitNode("132 мс"))

            instrumentation.runOnMainSync { state.value = state.value?.copy(localVideo = true) }
            val selfPreview = app.getString(R.string.call_video_self_preview)
            val camera = bounds(awaitNode(selfPreview))
            drag(camera,0f,(ping.top-camera.top-20).toFloat())
            await("Moving the camera across the ping badge should push the badge out of its way") {
                val cameraNow=findNode(selfPreview)?.let(::bounds) ?: return@await false
                val pingNow=findNode("132 мс")?.let(::bounds) ?: return@await false
                Rect.intersects(cameraNow,ping) && !Rect.intersects(cameraNow,pingNow)
            }
            val cameraByPing = bounds(awaitNode(selfPreview))
            val displacedPing = bounds(awaitNode("132 мс"))
            drag(displacedPing,(cameraByPing.centerX()-displacedPing.centerX()).toFloat(),
                (cameraByPing.centerY()-displacedPing.centerY()).toFloat())
            assertFalse("Dragging the ping badge toward the camera must not cover the preview",
                Rect.intersects(bounds(awaitNode("132 мс")),bounds(awaitNode(selfPreview))))
            drag(cameraByPing,-144f,80f)
            await("The camera preview must remain draggable near the badge") {
                findNode(selfPreview)?.let { bounds(it).centerX() < cameraByPing.centerX()-30 } == true
            }
            val microphoneLabel = app.getString(R.string.ui_microphone)
            val microphone = bounds(awaitNode(microphoneLabel))
            val movedCamera = bounds(awaitNode(selfPreview))
            drag(movedCamera,(microphone.centerX()-movedCamera.centerX()).toFloat(),
                (microphone.centerY()-movedCamera.centerY()).toFloat())
            await("The preview should be positioned across the bottom controls") {
                findNode(selfPreview)?.let { Rect.intersects(bounds(it),microphone) } == true
            }
            press(awaitNode(microphoneLabel))
            await("The microphone button should remain usable over the preview") { state.value?.muted == true }
            instrumentation.runOnMainSync { state.value = state.value?.copy(localVideo = false) }
            home()
            await { !BackgroundConnection.visible && findNode(expandPrefix,true) != null }
            SystemClock.sleep(300)
            val preview = bounds(awaitNode(expandPrefix, true))
            assertTrue("Video should use a floating preview", preview.height() > moved.height() * 2)
            assertEquals("The window must use the rotated portrait aspect ratio",9f/16f,
                preview.width().toFloat()/preview.height(),.04f)
            val untimed=app.getString(R.string.call_floating_expand_without_time)
            runBlocking { app.repository.showFloatingVideoDuration(false) }
            assertEquals("Hiding the timer should not change preview bounds", preview,bounds(awaitNode(untimed)))
            runBlocking { app.repository.showFloatingVideoDuration(true) }
            assertEquals(preview,bounds(awaitNode(expandPrefix,true)))
            pinchOpen(preview)
            await("Pinch should enlarge the preview") {
                findNode(expandPrefix, true)?.let { bounds(it).width() > preview.width() + 10 } == true
            }
            sendVideoFrame(video,0)
            await("The system window must follow landscape video") {
                findNode(expandPrefix,true)?.let { val box=bounds(it); box.width() > box.height() } == true
            }
            sendVideoFrame(video,90)
            await("The system window must follow portrait video when Submarine is backgrounded") {
                findNode(expandPrefix,true)?.let { val box=bounds(it); box.height() > box.width() } == true
            }
            expand(expandPrefix)
            await { BackgroundConnection.visible && findNode(videoControls) != null }
            assertEquals(call.id, state.value?.id)

            home()
            awaitNode(expandPrefix, true)
            instrumentation.runOnMainSync { state.value = state.value?.copy(phase = CallPhase.ENDED) }
            await { findNode(expandPrefix, true) == null && findNode(videoControls) == null }
        } finally {
            instrumentation.runOnMainSync {
                app.floatingCall.restoreInApp()
                state.value = null
                videoField.set(calls, null)
                video.release()
                activity?.finish()
            }
            factory.dispose()
            egl.release()
            runBlocking { app.repository.showFloatingVideoDuration(originalTimer) }
        }
    }

    private fun findNode(label: String, startsWith: Boolean = false): AccessibilityNodeInfo? {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            node ?: return null
            val description = (node.contentDescription ?: node.text)?.toString().orEmpty()
            if (node.isVisibleToUser && (if(startsWith) description.startsWith(label) else description == label)) return node
            for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        if (Build.VERSION.SDK_INT >= 33) automation.clearCache()
        val windows = automation.windows
        return windows.firstNotNullOfOrNull { find(it.root) } ?: find(automation.rootInActiveWindow)
    }

    private fun awaitNode(label: String, startsWith: Boolean = false): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        await("Missing control: " + label) { findNode(label, startsWith).also { node = it } != null }
        return checkNotNull(node)
    }

    private fun await(message: String = "Call window did not reach expected state", condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 6000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(80)
        }
        assertTrue(message, condition())
    }

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)

    private fun press(node: AccessibilityNodeInfo) {
        val target = bounds(node)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,target.exactCenterX(),target.exactCenterY(),0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event,true)) } finally { event.recycle() }
            if(action == MotionEvent.ACTION_DOWN) SystemClock.sleep(35)
        }
    }

    private fun expand(label: String) {
        SystemClock.sleep(550)
        press(awaitNode(label, true))
    }

    private fun home() {
        val down = SystemClock.uptimeMillis()
        assertTrue(automation.injectInputEvent(KeyEvent(down,down,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_HOME,0),true))
        assertTrue(automation.injectInputEvent(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,KeyEvent.KEYCODE_HOME,0),true))
    }

    private fun sendVideoFrame(video: CallVideo, rotation: Int) {
        val frame = VideoFrame(JavaI420Buffer.allocate(320,180),rotation,System.nanoTime())
        try { video.remote.onFrame(frame) } finally { frame.release() }
    }

    private fun drag(from: Rect, dx: Float = -144f, dy: Float = 0f) {
        val down = SystemClock.uptimeMillis()
        val x = from.exactCenterX()
        val y = from.exactCenterY()
        fun touch(action: Int, progress: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,x+dx*progress,y+dy*progress,0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event,true)) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN,0f)
        for(step in 1..8) {
            SystemClock.sleep(18)
            touch(MotionEvent.ACTION_MOVE,step/8f)
        }
        touch(MotionEvent.ACTION_UP,1f)
    }

    private fun pinchOpen(from: Rect) {
        val down = SystemClock.uptimeMillis()
        val x = from.exactCenterX()
        val y = from.exactCenterY()
        val props = Array(2) { index -> MotionEvent.PointerProperties().apply {
            id = index
            toolType = MotionEvent.TOOL_TYPE_FINGER
        } }
        fun touch(action: Int, count: Int, radius: Float) {
            val coords = Array(2) { index -> MotionEvent.PointerCoords().apply {
                this.x = x + if(index == 0) -radius else radius
                this.y = y
                pressure = 1f
                size = .1f
            } }
            val event = MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,count,props,coords,
                0,0,1f,1f,0,0,InputDevice.SOURCE_TOUCHSCREEN,0)
            try { assertTrue(automation.injectInputEvent(event,true)) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN,1,16f)
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),2,16f)
        for(step in 1..12) {
            SystemClock.sleep(18)
            touch(MotionEvent.ACTION_MOVE,2,16f+from.width()/40f*step)
        }
        touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),2,16f+from.width()*.3f)
        touch(MotionEvent.ACTION_UP,1,16f+from.width()*.3f)
    }
}
