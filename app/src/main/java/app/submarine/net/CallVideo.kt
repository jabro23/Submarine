package app.submarine.net

import android.content.Context
import org.webrtc.*

/** The renderer can disappear before or after the native track. */
class CallFrames : VideoSink {
    @Volatile var sink: VideoSink? = null
    override fun onFrame(frame: VideoFrame) { sink?.onFrame(frame) }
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
