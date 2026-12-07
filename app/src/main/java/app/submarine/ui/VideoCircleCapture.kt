package app.submarine.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.*
import java.io.File
import kotlin.coroutines.resumeWithException

internal const val VIDEO_CIRCLE_SECONDS = 45

internal data class VideoCircleControls(val front:Boolean = true, val light:Boolean = false)
internal data class VideoCircleCamera(val id:String,val front:Boolean,val flash:Boolean)

internal fun videoCircleCameras(context: Context): List<VideoCircleCamera> = runCatching {
    val manager=context.getSystemService(CameraManager::class.java)
    manager.cameraIdList.mapNotNull { id ->
        val camera=manager.getCameraCharacteristics(id)
        val facing=camera.get(CameraCharacteristics.LENS_FACING)
        if(facing!=CameraCharacteristics.LENS_FACING_FRONT && facing!=CameraCharacteristics.LENS_FACING_BACK) null
        else VideoCircleCamera(id,facing==CameraCharacteristics.LENS_FACING_FRONT,
            camera.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)==true)
    }.distinctBy { it.front }
}.getOrDefault(emptyList())

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal suspend fun recordVideoCircle(
    context: Context,
    texture: SurfaceTexture,
    rotation: Int,
    file: File,
    cameras: List<VideoCircleCamera>,
    controls: StateFlow<VideoCircleControls>,
    amplitude: kotlinx.coroutines.flow.MutableStateFlow<Float>?,
    recording: suspend () -> Boolean
): Boolean {
    val thread=HandlerThread("Submarine video circle").apply { start() }
    val handler=Handler(thread.looper)
    return try {
        withContext(handler.asCoroutineDispatcher()) {
            captureVideoCircle(context,texture,rotation,file,cameras,controls,amplitude,recording,handler)
        }
    } finally { thread.quitSafely() }
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private suspend fun captureVideoCircle(
    context: Context, texture: SurfaceTexture, rotation: Int, file: File,
    cameras: List<VideoCircleCamera>, controls: StateFlow<VideoCircleControls>,amplitude:kotlinx.coroutines.flow.MutableStateFlow<Float>?,
    recording: suspend () -> Boolean, handler: Handler
): Boolean = coroutineScope {
    val manager = context.getSystemService(CameraManager::class.java)
    val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
    val side=480
    try {
        recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        recorder.setVideoSize(side,side)
        recorder.setVideoFrameRate(24)
        recorder.setVideoEncodingBitRate(1_200_000)
        recorder.setAudioChannels(1)
        recorder.setAudioSamplingRate(48_000)
        recorder.setAudioEncodingBitRate(128_000)
        recorder.setOutputFile(file.absolutePath)
        recorder.prepare()
        VideoCircleRenderer(texture,recorder.surface,side).use { renderer ->
            val initialReady=CompletableDeferred<Unit>()
            val renderFailure=CompletableDeferred<Throwable>()
            renderer.error={ renderFailure.complete(it) }
            val capture=launch {
                controls.map { it.front }.distinctUntilChanged().collectLatest { front ->
                    val camera=cameras.firstOrNull { it.front==front } ?: cameras.first()
                    val chars=manager.getCameraCharacteristics(camera.id)
                    val sizes=chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                    val size=sizes.filter { it.width<=1280 && it.height<=720 && it.width>=320 }
                        .minByOrNull { kotlin.math.abs(it.width*it.height-640*480) } ?: Size(640,480)
                    val orientation=chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    val device=openCircleCamera(manager,camera.id,handler)
                    try {
                        val target=renderer.cameraSurface(size.width,size.height,orientation,rotation,camera.front,handler)
                        val session=circleSession(device,target,handler)
                        try {
                            val request=device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            request.addTarget(target)
                            if(Build.VERSION.SDK_INT>=31 && chars.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)
                                    ?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)==true) {
                                request.set(CaptureRequest.SCALER_ROTATE_AND_CROP,CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
                            }
                            controls.map { !camera.front && camera.flash && it.front==camera.front && it.light }.distinctUntilChanged()
                                .collect { torch ->
                                    if(camera.flash) request.set(CaptureRequest.FLASH_MODE,
                                        if(torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                                    session.setRepeatingRequest(request.build(),null,handler)
                                    initialReady.complete(Unit)
                                }
                        } finally { session.close() }
                    } finally { device.close() }
                }
            }
            try {
                withTimeout(4500) { initialReady.await() }
                recorder.start()
                renderer.saving=true
                val meter=amplitude?.let { level -> launch {
                    while(isActive) {
                        level.value=((runCatching { recorder.maxAmplitude }.getOrDefault(0)-450)/9_500f).coerceIn(0f,1f)
                        delay(65)
                    }
                } }
                val userStop=async(Dispatchers.Main.immediate) { recording() }
                val save=try {
                    kotlinx.coroutines.selects.select<Boolean> {
                        userStop.onAwait { it }
                        renderFailure.onAwait { throw it }
                    }
                } finally {
                    meter?.cancel()
                    amplitude?.value=0f
                    userStop.cancel()
                }
                renderer.saving=false
                if(save) recorder.stop()
                save
            } finally {
                renderer.saving=false
                withContext(NonCancellable) { capture.cancelAndJoin() }
            }
        }
    } finally { recorder.release() }
}

@SuppressLint("MissingPermission")
private suspend fun openCircleCamera(manager:CameraManager,id:String,handler:Handler):CameraDevice =
    suspendCancellableCoroutine { continuation ->
        manager.openCamera(id,object:CameraDevice.StateCallback() {
            override fun onOpened(value:CameraDevice) {
                if(continuation.isActive) continuation.resume(value) { _, opened, _ -> opened.close() }
                else value.close()
            }
            override fun onDisconnected(value:CameraDevice) = cameraUnavailable(value)
            override fun onError(value:CameraDevice,errorCode:Int) = cameraUnavailable(value)
            private fun cameraUnavailable(value: CameraDevice) {
                value.close()
                if(continuation.isActive) continuation.resumeWithException(IllegalStateException("Камера недоступна"))
            }
        },handler)
    }

@Suppress("DEPRECATION")
private suspend fun circleSession(device:CameraDevice,target:Surface,handler:Handler):CameraCaptureSession =
    suspendCancellableCoroutine { continuation ->
        device.createCaptureSession(listOf(target),object:CameraCaptureSession.StateCallback() {
            override fun onConfigured(value:CameraCaptureSession) {
                if(continuation.isActive) continuation.resume(value) { _, opened, _ -> opened.close() }
                else value.close()
            }
            override fun onConfigureFailed(value:CameraCaptureSession) {
                value.close()
                if(continuation.isActive) continuation.resumeWithException(IllegalStateException("Не удалось настроить камеру"))
            }
        },handler)
    }
