package app.submarine

import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.VideoCircleControls
import app.submarine.ui.recordVideoCircle
import app.submarine.ui.videoCircleCameras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class VideoCircleLandscapeDeviceTest {
    @Test fun physicalTelephotoSwitchKeepsRecording() = runBlocking {
        val registry=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("videoCircleDeviceTest")=="true")
        val context=registry.targetContext
        val cameras=videoCircleCameras(context)
        val rear=cameras.first { !it.front }
        assumeTrue("No exposed telephoto lens",rear.teleId!=null)
        val controls=MutableStateFlow(VideoCircleControls(front=false))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val preview=CompletableDeferred<SurfaceTexture>()
            val frames=java.util.concurrent.atomic.AtomicInteger()
            scenario.onActivity { activity ->
                activity.setContent {
                    AndroidView(factory={ ctx -> TextureView(ctx).apply {
                        surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surface:SurfaceTexture,w:Int,h:Int) { preview.complete(surface) }
                            override fun onSurfaceTextureSizeChanged(surface:SurfaceTexture,w:Int,h:Int) = Unit
                            override fun onSurfaceTextureDestroyed(surface:SurfaceTexture)=true
                            override fun onSurfaceTextureUpdated(surface:SurfaceTexture) { frames.incrementAndGet() }
                        }
                    } },modifier=Modifier.fillMaxSize())
                }
            }
            val texture=withTimeout(8000) { preview.await() }
            val file=File.createTempFile("lens-check-",".mp4",context.cacheDir)
            try {
                assertTrue(recordVideoCircle(context,texture,0,file,cameras,controls,null,stabilization=true) {
                    delay(700)
                    val initial=frames.get()
                    controls.value=controls.value.copy(telephoto=true)
                    delay(1800)
                    assertTrue("Physical camera was rejected",controls.value.telephoto)
                    assertTrue("No frames after lens switch",frames.get()>initial+5)
                    controls.value=controls.value.copy(zoom=2f)
                    delay(700)
                    val enlarged=frames.get()
                    controls.value=controls.value.copy(zoom=1f)
                    delay(700)
                    assertTrue("Pinch zoom must stay on the physical camera",controls.value.telephoto)
                    assertTrue("No frames after zooming back out",frames.get()>enlarged+5)
                    controls.value=controls.value.copy(telephoto=false)
                    delay(900)
                    true
                })
                MediaMetadataRetriever().use { metadata ->
                    metadata.setDataSource(file.path)
                    assertNotNull(metadata.getFrameAtTime(1_500_000))
                }
            } finally { file.delete() }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun recordsASquareSelfieInBothLandscapeDirections() = runBlocking {
        val registry=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("videoCircleDeviceTest")=="true")
        val context=registry.targetContext
        val cameras=videoCircleCameras(context)
        assertTrue("A front-facing camera is required",cameras.any { it.front })
        val rotations=mutableSetOf<Int>()
        for(orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE)) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val preview=CompletableDeferred<SurfaceTexture>()
                scenario.onActivity { activity ->
                    activity.requestedOrientation=orientation
                    activity.setContent {
                        AndroidView(factory={ ctx -> TextureView(ctx).apply {
                            surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: SurfaceTexture,width:Int,height:Int) {
                                    if(width>height) preview.complete(surface)
                                }
                                override fun onSurfaceTextureSizeChanged(surface:SurfaceTexture,width:Int,height:Int) {
                                    if(width>height) preview.complete(surface)
                                }
                                override fun onSurfaceTextureDestroyed(surface:SurfaceTexture)=true
                                override fun onSurfaceTextureUpdated(surface:SurfaceTexture) {}
                            }
                        } },modifier=Modifier.fillMaxSize())
                    }
                }
                val texture=withTimeout(8_000) { preview.await() }
                delay(400)
                var rotation=Surface.ROTATION_0
                scenario.onActivity { rotation=it.windowManager.defaultDisplay.rotation }
                val degrees=if(rotation==Surface.ROTATION_90) 90 else 270
                assertTrue(rotation==Surface.ROTATION_90 || rotation==Surface.ROTATION_270)
                rotations+=rotation
                val file=File.createTempFile("circle-device-",".mp4",context.cacheDir)
                try {
                    assertTrue(recordVideoCircle(context,texture,degrees,file,cameras,
                        MutableStateFlow(VideoCircleControls(front=true)),null) {
                        delay(1_200)
                        true
                    })
                    MediaMetadataRetriever().use { metadata ->
                        metadata.setDataSource(file.path)
                        assertEquals("480",metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                        assertEquals("480",metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                        assertEquals("0",metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
                        assertNotNull(metadata.getFrameAtTime(500_000))
                    }
                } finally {
                    file.delete()
                }
            }
        }
        assertEquals(setOf(Surface.ROTATION_90,Surface.ROTATION_270),rotations)
    }
}
