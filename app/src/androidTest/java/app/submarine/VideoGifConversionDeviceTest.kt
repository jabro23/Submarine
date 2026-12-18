package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.data.Repository
import app.submarine.net.digest
import app.submarine.ui.VideoGifDialog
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
    @Test fun previewReportsGenerationAndRevealsItsSize() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext.applicationContext as SubmarineApp
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"video-gif-preview").toFile()
        fun find(node:AccessibilityNodeInfo?,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null) return null
            if(predicate(node)) return node
            for(i in 0 until node.childCount) find(node.getChild(i),predicate)?.let { return it }
            return null
        }
        fun node(predicate:(AccessibilityNodeInfo)->Boolean)=find(instrumentation.uiAutomation.rootInActiveWindow,predicate)
        fun waitFor(timeout:Long=10_000,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo {
            val end=SystemClock.elapsedRealtime()+timeout
            while(SystemClock.elapsedRealtime()<end) {
                node(predicate)?.let { return it }
                SystemClock.sleep(40)
            }
            throw AssertionError("Expected preview element did not become visible")
        }
        try {
            val video=File(root,"source.mp4")
            instrumentation.context.assets.open("circle-preview-24fps.mp4").use { input ->
                video.outputStream().use { input.copyTo(it) }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme { VideoGifDialog(app.repository,Uri.fromFile(video),close={},saved={}) }
                } }
                waitFor { it.text?.toString()?.contains("Разрешение")==true }
                val button={ node { it.isVisibleToUser && it.text?.toString()=="Предпросмотр" } }
                repeat(6) {
                    if(button()==null) {
                        val scroll=node { it.isScrollable }
                        assertNotNull(scroll)
                        scroll?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        SystemClock.sleep(300)
                    }
                }
                val previewButton=checkNotNull(button()) { "Preview button must be visible after scrolling" }
                val buttonBounds=Rect().also { previewButton.getBoundsInScreen(it) }
                instrumentation.uiAutomation.executeShellCommand("input tap ${buttonBounds.centerX()} ${buttonBounds.centerY()}").use {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
                }
                waitFor { it.isVisibleToUser && (it.text?.toString()?.startsWith("Создаём GIF")==true ||
                    it.text?.toString()?.startsWith("Подготавливаем предпросмотр")==true) }
                val size=waitFor(60_000) { it.isVisibleToUser && it.text?.toString()?.startsWith("Размер ")==true }
                val bounds=Rect().also { size.getBoundsInScreen(it) }
                assertTrue("The bottom of the preview must scroll into view",bounds.height()>0)
                waitFor { it.isEnabled && it.text?.toString()=="Сохранить" }
            }
        } finally { root.deleteRecursively() }
    }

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
            val generated=GifQuality.entries.associateWith { quality ->
                convertVideo(context,uri,info,GifConversion(0,duration,240,quality)) {}
            }
            for((quality,encoded) in generated) {
                val frame=checkNotNull(BitmapFactory.decodeByteArray(encoded,0,encoded.size))
                val source=MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(context,uri)
                    checkNotNull(retriever.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST,frame.width,frame.height))
                }
                try {
                    val width=minOf(frame.width,source.width)
                    val height=minOf(frame.height,source.height)
                    var error=0L
                    var count=0
                    for(y in 0 until height step 3) for(x in 0 until width step 3) {
                        val original=source.getPixel(x,y)
                        val converted=frame.getPixel(x,y)
                        for(shift in listOf(0,8,16)) {
                            error+=kotlin.math.abs((original ushr shift and 255)-(converted ushr shift and 255))
                            count++
                        }
                    }
                    assertTrue("$quality mean color error: ${error.toDouble()/count}",error.toDouble()/count<20)
                } finally { frame.recycle(); source.recycle() }
            }
            val bytes=generated.getValue(GifQuality.MEDIUM)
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
