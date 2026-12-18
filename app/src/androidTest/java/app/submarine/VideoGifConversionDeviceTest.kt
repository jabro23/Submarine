package app.submarine

import android.content.ContextWrapper
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.data.Repository
import app.submarine.net.digest
import app.submarine.ui.GifConversion
import app.submarine.ui.GifQuality
import app.submarine.ui.convertVideo
import app.submarine.ui.videoInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class VideoGifConversionDeviceTest {
    @Test fun videoProducesAnimatedGifAndCanBeAttachedFromLibrary()=runBlocking<Unit> {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"video-gif").toFile()
        val context=object:ContextWrapper(app) {
            override fun getCacheDir()=root
            override fun getFilesDir()=root
        }
        try {
            val video=File(root,"source.mp4")
            instrumentation.context.assets.open("circle-preview-24fps.mp4").use { input ->
                video.outputStream().use { input.copyTo(it) }
            }
            val uri=Uri.fromFile(video)
            val info=videoInfo(context,uri)
            val duration=minOf(info.durationMs,1_000L)
            val bytes=convertVideo(context,uri,info,GifConversion(0,duration,240,GifQuality.MEDIUM)) {}
            val animation=ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
            assertTrue(animation is AnimatedImageDrawable)
            assertTrue(maxOf(animation.intrinsicWidth,animation.intrinsicHeight)<=240)
            val originalRatio=info.width.toFloat()/info.height
            val generatedRatio=animation.intrinsicWidth.toFloat()/animation.intrinsicHeight
            assertEquals(originalRatio,generatedRatio,.03f)
            val repo=Repository(context).also { it.load() }
            assertTrue(repo.attachmentCache.saveGif(bytes))
            val hash=digest(bytes)
            assertEquals(listOf(hash),repo.attachmentCache.savedGifs())
            assertNotNull(repo.attachmentCache.gifLibraryPoster(hash))
            assertNotNull(repo.attachmentCache.peekLibraryPoster(hash))
            val attachment=repo.attachSavedGif(hash)
            assertEquals("image/gif",attachment.mime)
            assertArrayEquals(bytes,repo.attachmentBytes(repo.identity.id,attachment))
        } finally { root.deleteRecursively() }
    }
}
