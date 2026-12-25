package app.submarine.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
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

internal data class VideoCircleControls(val front:Boolean = true, val light:Boolean = false,val zoom:Float=1f,val telephoto:Boolean=false)
internal data class VideoCircleCamera(val id:String,val front:Boolean,val flash:Boolean,val maxZoom:Float=1f,val teleZoom:Float?=null,val teleId:String?=null,val stabilization:Boolean=false) {
    fun zoomLimit(telephoto:Boolean):Float = if(telephoto) maxZoom.coerceAtMost(6f) else maxZoom
}

private fun CameraCharacteristics.videoStabilization() =
    get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)==true

private fun CameraCharacteristics.opticalStabilization() =
    get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)==true

internal fun videoCircleCameras(context: Context): List<VideoCircleCamera> = runCatching {
    val manager=context.getSystemService(CameraManager::class.java)
    manager.cameraIdList.mapNotNull { id ->
        val camera=manager.getCameraCharacteristics(id)
        val facing=camera.get(CameraCharacteristics.LENS_FACING)
        if(facing!=CameraCharacteristics.LENS_FACING_FRONT && facing!=CameraCharacteristics.LENS_FACING_BACK) null
        else {
            val maxZoom=if(Build.VERSION.SDK_INT>=30) camera.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
                else null
            val limit=maxZoom ?: camera.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            // Angle of view depends on the sensor size as well as focal length.
            fun lensScale(chars:CameraCharacteristics):Float? {
                val focal=chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
                val width=chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
                return if(width>0f && focal>0f) focal/width else null
            }
            val main=lensScale(camera)
            val tele=if(Build.VERSION.SDK_INT>=28 && facing==CameraCharacteristics.LENS_FACING_BACK && main!=null) {
                camera.physicalCameraIds.mapNotNull { physical ->
                    val lens=runCatching { manager.getCameraCharacteristics(physical) }.getOrNull() ?: return@mapNotNull null
                    val scale=lensScale(lens) ?: return@mapNotNull null
                    val ratio=scale/main
                    if(ratio>=1.5f && lens.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                            ?.getOutputSizes(SurfaceTexture::class.java)?.isNotEmpty()==true) physical to ratio else null
                }.maxByOrNull { it.second }
            } else null
            VideoCircleCamera(id,facing==CameraCharacteristics.LENS_FACING_FRONT,
                camera.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)==true,limit.coerceAtLeast(1f),tele?.second,tele?.first,
                camera.videoStabilization() || camera.opticalStabilization() || tele?.first?.let {
                    val lens=manager.getCameraCharacteristics(it)
                    lens.videoStabilization() || lens.opticalStabilization()
                }==true)
        }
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
    controls: MutableStateFlow<VideoCircleControls>,
    amplitude: kotlinx.coroutines.flow.MutableStateFlow<Float>?,
    stabilization:Boolean=false,
    recording: suspend () -> Boolean
): Boolean {
    val thread=HandlerThread("Submarine video circle").apply { start() }
    val handler=Handler(thread.looper)
    return try {
        withContext(handler.asCoroutineDispatcher()) {
            captureVideoCircle(context,texture,rotation,file,cameras,controls,amplitude,stabilization,recording,handler)
        }
    } finally { thread.quitSafely() }
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private suspend fun captureVideoCircle(
    context: Context, texture: SurfaceTexture, rotation: Int, file: File,
    cameras: List<VideoCircleCamera>, controls: MutableStateFlow<VideoCircleControls>,amplitude:kotlinx.coroutines.flow.MutableStateFlow<Float>?,
    stabilization:Boolean,recording: suspend () -> Boolean, handler: Handler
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
                controls.map { it.front to it.telephoto }.distinctUntilChanged().collectLatest { (front,telephoto) ->
                    val camera=cameras.firstOrNull { it.front==front } ?: cameras.first()
                    val physicalId=camera.teleId.takeIf { telephoto && !camera.front }
                    renderer.lensZoom=1f
                    try {
                    val chars=manager.getCameraCharacteristics(physicalId ?: camera.id)
                    val sizes=chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                    val size=sizes.filter { it.width<=1280 && it.height<=720 && it.width>=320 }
                        .minByOrNull { kotlin.math.abs(it.width*it.height-640*480) } ?: Size(640,480)
                    val orientation=chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    val device=openCircleCamera(manager,camera.id,handler)
                    try {
                        val target=renderer.cameraSurface(size.width,size.height,orientation,rotation,camera.front,handler)
                        val session=circleSession(device,target,handler,physicalId)
                        try {
                            val request=device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            request.addTarget(target)
                            val video=stabilization && !chars.opticalStabilization() && chars.videoStabilization()
                            val optical=stabilization && !video && chars.opticalStabilization()
                            if(chars.videoStabilization()) request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                if(video) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                            if(chars.opticalStabilization()) request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                if(optical) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                            if(Build.VERSION.SDK_INT>=31 && chars.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)
                                    ?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)==true) {
                                request.set(CaptureRequest.SCALER_ROTATE_AND_CROP,CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
                            }
                            val sensor=chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                            var submitted=false
                            controls.filter { it.front==front && it.telephoto==telephoto }.collect { control ->
                                    val torch=!camera.front && !telephoto && control.light
                                    val zoom=control.zoom.coerceIn(1f,camera.zoomLimit(telephoto))
                                    if(physicalId!=null) {
                                        renderer.lensZoom=zoom
                                        if(submitted) return@collect
                                    }
                                    else if(Build.VERSION.SDK_INT>=30 && chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)!=null) {
                                        request.set(CaptureRequest.CONTROL_ZOOM_RATIO,zoom)
                                    } else if(sensor!=null) {
                                        val halfWidth=(sensor.width()/zoom/2).toInt().coerceAtLeast(1)
                                        val halfHeight=(sensor.height()/zoom/2).toInt().coerceAtLeast(1)
                                        request.set(CaptureRequest.SCALER_CROP_REGION,android.graphics.Rect(
                                            sensor.centerX()-halfWidth,sensor.centerY()-halfHeight,
                                            sensor.centerX()+halfWidth,sensor.centerY()+halfHeight))
                                    }
                                    if(camera.flash) request.set(CaptureRequest.FLASH_MODE,
                                        if(torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                                    session.setRepeatingRequest(request.build(),null,handler)
                                    submitted=true
                                    initialReady.complete(Unit)
                                }
                        } finally { session.close() }
                    } finally { device.close() }
                    } catch(e:CancellationException) { throw e }
                    catch(e:Exception) {
                        if(physicalId==null) throw e
                        android.util.Log.w("SubmarineCapture","Physical camera unavailable",e)
                        controls.update { if(it.telephoto) it.copy(telephoto=false,zoom=1f) else it }
                        withContext(Dispatchers.Main.immediate) {
                            android.widget.Toast.makeText(context,"Телеобъектив недоступен. Включена основная камера",android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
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
private suspend fun circleSession(device:CameraDevice,target:Surface,handler:Handler,physicalId:String?):CameraCaptureSession =
    suspendCancellableCoroutine { continuation ->
        val callback=object:CameraCaptureSession.StateCallback() {
            override fun onConfigured(value:CameraCaptureSession) {
                if(continuation.isActive) continuation.resume(value) { _, opened, _ -> opened.close() }
                else value.close()
            }
            override fun onConfigureFailed(value:CameraCaptureSession) {
                value.close()
                if(continuation.isActive) continuation.resumeWithException(IllegalStateException("Не удалось настроить камеру"))
            }
        }
        if(Build.VERSION.SDK_INT<28 || physicalId==null) device.createCaptureSession(listOf(target),callback,handler)
        else {
            val output=OutputConfiguration(target).apply { setPhysicalCameraId(physicalId) }
            device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                listOf(output),{ task -> handler.post(task) },callback))
        }
    }
