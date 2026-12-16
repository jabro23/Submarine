package app.submarine.net

import android.content.Context
import android.util.Size
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.*

/** The renderer can disappear before or after the native track. */
class CallFrames : VideoSink {
    private val sinks = CopyOnWriteArraySet<VideoSink>()
    private val dimensions = MutableStateFlow<Size?>(null)
    val frameSize = dimensions.asStateFlow()
    fun addSink(sink: VideoSink) { sinks.add(sink) }
    fun removeSink(sink: VideoSink) { sinks.remove(sink) }
    override fun onFrame(frame: VideoFrame) {
        val width = frame.rotatedWidth
        val height = frame.rotatedHeight
        val previous = dimensions.value
        if (width > 0 && height > 0 && (previous?.width != width || previous.height != height)) {
            dimensions.value = Size(width,height)
        }
        sinks.forEach { it.onFrame(frame) }
    }
}

internal class CallVideo(private val context: Context, val egl: EglBase, factory: PeerConnectionFactory) {
    private val source = factory.createVideoSource(false)
    val track: VideoTrack = factory.createVideoTrack("camera",source)
    val preview = CallFrames()
    val remote = CallFrames()
    private var capturer: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    init { track.setEnabled(false); track.addSink(preview) }
    fun start(events: CameraVideoCapturer.CameraEventsHandler): Boolean {
        val devices: CameraEnumerator = if(Camera2Enumerator.isSupported(context)) Camera2Enumerator(context) else Camera1Enumerator(false)
        val name = devices.deviceNames.firstOrNull(devices::isFrontFacing) ?: devices.deviceNames.first()
        val camera = checkNotNull(devices.createCapturer(name,events))
        capturer = camera
        helper = checkNotNull(SurfaceTextureHelper.create("SubmarineCamera",egl.eglBaseContext))
        camera.initialize(helper,context,source.capturerObserver)
        camera.startCapture(640,480,20)
        track.setEnabled(true)
        return devices.isFrontFacing(name)
    }
    fun switch(handler: CameraVideoCapturer.CameraSwitchHandler) { capturer?.switchCamera(handler) }
    fun stop() {
        track.setEnabled(false)
        capturer?.let { runCatching { it.stopCapture() }; it.dispose() }
        capturer=null; helper?.dispose(); helper=null
    }
    fun release() { stop(); track.removeSink(preview); track.dispose(); source.dispose() }
}
