package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.graphics.asAndroidBitmap
import app.submarine.core.Attachment
import app.submarine.core.newId
import app.submarine.data.AttachmentCache
import app.submarine.data.CIRCLE_PREVIEW_FPS
import app.submarine.data.CIRCLE_PREVIEW_MAX_SECONDS
import app.submarine.data.EncryptedFiles
import app.submarine.data.CirclePreviewAtlas
import app.submarine.data.MediaPreviewWork
import app.submarine.data.mediaPreviewWorker
import app.submarine.data.decodeCirclePreview
import app.submarine.net.digest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class AttachmentCacheTest {
    @Test fun nonSquareDimensionsSurviveReopeningWithoutDecodingTheImageAgain() = runBlocking {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"preview-dimensions-").toFile()
        val local=object:ContextWrapper(target) {
            override fun getCacheDir()=root
            override fun getSharedPreferences(name:String,mode:Int)=super.getSharedPreferences("$name-${root.name}",mode)
        }
        try {
            val bitmap=Bitmap.createBitmap(96,48,Bitmap.Config.ARGB_8888)
            val bytes=ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,output))
                bitmap.recycle()
                output.toByteArray()
            }
            val file=Attachment(newId(),"preview.png","image/png",bytes.size,digest(bytes))
            val first=AttachmentCache(local)
            first.load("author",file,false) { bytes }
            val reopened=AttachmentCache(local)
            reopened.warmPreviewDimensions()
            assertNull(reopened.peek("author",file,false))
            assertEquals(androidx.compose.ui.unit.IntSize(96,48),reopened.peekPreviewDimensions("author",file))
            reopened.clear()
            val cleared=AttachmentCache(local).also { it.warmPreviewDimensions() }
            assertNull(cleared.peekPreviewDimensions("author",file))
        } finally {
            target.deleteSharedPreferences("attachment-preview-dimensions-${root.name}")
            check(root.canonicalFile.parentFile==target.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun streamsLongCircleAndReplaysPagesWithoutWaitingForIdle() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val target=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"long-circle-").toFile()
        val local=object:ContextWrapper(target) { override fun getCacheDir()=root }
        try {
            val input=root.resolve("source.mp4").apply {
                ins.context.assets.open("circle-preview-24fps.mp4").use { stream -> outputStream().use { stream.copyTo(it) } }
            }
            val output=root.resolve("long.mp4")
            val extractor=android.media.MediaExtractor()
            val muxer=android.media.MediaMuxer(output.path,android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                extractor.setDataSource(input.path)
                val track=(0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/")==true
                }
                val format=extractor.getTrackFormat(track)
                val duration=format.getLong(android.media.MediaFormat.KEY_DURATION)
                extractor.selectTrack(track)
                val destination=muxer.addTrack(format)
                muxer.start()
                val buffer=java.nio.ByteBuffer.allocateDirect(1024*1024)
                val info=android.media.MediaCodec.BufferInfo()
                repeat(2) { pass ->
                    extractor.seekTo(0,android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    while(extractor.sampleTime>=0) {
                        buffer.clear()
                        val size=extractor.readSampleData(buffer,0)
                        if(size<0) break
                        info.set(0,size,pass*duration+extractor.sampleTime,extractor.sampleFlags)
                        muxer.writeSampleData(destination,buffer,info)
                        extractor.advance()
                    }
                }
                muxer.stop()
            } finally { extractor.release(); muxer.release() }
            val bytes=output.readBytes()
            val hash=digest(bytes)
            val cache=AttachmentCache(local)
            val sizes=mutableListOf<Int>()
            cache.streamCirclePreview(hash,0,awaitIdle={},original={bytes}) { frames ->
                sizes.add(frames.size)
                assertEquals(app.submarine.data.CIRCLE_PREVIEW_FRAME_SIZE,frames.first().size)
            }
            assertEquals(1,sizes.first())
            assertTrue(sizes.all { it<=16 })
            assertTrue(sizes.sum()>240)
            var replayed=0
            AttachmentCache(local).streamCirclePreview(hash,0,awaitIdle={ error("A cached page must be read while scrolling") },
                original={ error("A cached sequence must not reopen the video") }) { replayed+=it.size }
            assertEquals(sizes.sum(),replayed)
        } finally {
            check(root.canonicalFile.parentFile==target.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun playingGifCreatesReusablePosterBeforeReturning() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val target=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"gif-poster-").toFile()
        val local=object:ContextWrapper(target) { override fun getCacheDir()=root }
        val bytes=ins.context.assets.open("preview-animation.gif").use { it.readBytes() }
        val file=Attachment(newId(),"preview.gif","image/gif",bytes.size,digest(bytes))
        try {
            val cache=AttachmentCache(local)
            assertTrue(cache.load("author",file,false) { bytes } is android.graphics.drawable.AnimatedImageDrawable)
            val first=cache.peek("author",file,false,still=true)
            assertTrue(first is android.graphics.drawable.BitmapDrawable)
            val reopened=AttachmentCache(local).load("author",file,false,still=true,
                awaitIdle={ error("A cached poster must not wait for scrolling to stop") }) {
                error("Revisiting the GIF must use the saved poster")
            }
            assertEquals(checkNotNull(first).intrinsicWidth,reopened.intrinsicWidth)
            assertEquals(first.intrinsicHeight,reopened.intrinsicHeight)
        } finally {
            check(root.canonicalFile.parentFile==target.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun circleDecodeParksDuringScrollAndResumesWithoutLosingFrames() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().context
        val bytes=context.assets.open("circle-preview-24fps.mp4").use { it.readBytes() }
        val work=MediaPreviewWork()
        val first=CompletableDeferred<Unit>()
        val pausedCount=java.util.concurrent.atomic.AtomicInteger()
        val loading=async(mediaPreviewWorker) {
            decodeCirclePreview(bytes,work::awaitIdle) {
                pausedCount.set(it.size)
                if(it.size==1) {
                    work.setIdle(false)
                    first.complete(Unit)
                }
            }
        }
        try {
            withTimeout(5_000) { first.await() }
            delay(240)
            assertEquals(1,pausedCount.get())
            assertFalse(loading.isCompleted)
        } finally { work.setIdle(true) }
        assertEquals(240,withTimeout(20_000) { loading.await() }.size)
    }

    @Test fun adjacentCircleFramesShareTextureAndKeepTheirOwnPixels() {
        val red=Bitmap.createBitmap(8,8,Bitmap.Config.RGB_565).apply { eraseColor(Color.RED) }
        val blue=Bitmap.createBitmap(8,8,Bitmap.Config.RGB_565).apply { eraseColor(Color.BLUE) }
        val atlas=CirclePreviewAtlas()
        assertEquals(1,atlas.append(listOf(red,blue),false)?.frames?.size)
        val frames=checkNotNull(atlas.append(List(18) { if(it%2==0) red else blue },true)).frames
        assertEquals(18,frames.size)
        assertSame(frames[1].image,frames[16].image)
        assertNotSame(frames[16].image,frames[17].image)
        for((index,frame) in frames.withIndex()) {
            val pixel=frame.image.asAndroidBitmap().getPixel(frame.x+4,frame.y+4)
            assertEquals(if(index%2==0) Color.RED else Color.BLUE,pixel)
        }
    }

    @Test fun slowPhotoReadDoesNotBlockCirclePreviewCache() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val cache=AttachmentCache(context)
        val suffix=newId()
        val photoHash=digest(suffix.encodeToByteArray())
        val photo=Attachment(newId(),"fixture.png","image/png",1,photoHash)
        val requested=CompletableDeferred<Unit>()
        val allowPhoto=CompletableDeferred<Unit>()
        val bitmap=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888)
        val png=ByteArrayOutputStream().use { buffer ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,buffer))
            buffer.toByteArray()
        }
        val loading=async { cache.load(suffix,photo,false) { requested.complete(Unit); allowPhoto.await(); png } }
        try {
            withTimeout(3_000) {
                requested.await()
                assertEquals(1,cache.loadCircleFrames(digest("circle-$suffix".encodeToByteArray())) { listOf(bitmap) }.size)
            }
        } finally { allowPhoto.complete(Unit) }
        assertNotNull(loading.await())
    }

    @Test fun circlePreviewDecodesTenSecondsInOrderAndPublishesEarly() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().context
        val bytes=context.assets.open("circle-preview-24fps.mp4").use { it.readBytes() }
        val prefixSizes=mutableListOf<Int>()
        val started=SystemClock.elapsedRealtime()
        var firstMillis=0L
        val frames=decodeCirclePreview(bytes) {
            if(prefixSizes.isEmpty()) firstMillis=SystemClock.elapsedRealtime()-started
            prefixSizes.add(it.size)
        }
        android.util.Log.i("CirclePreviewTest","first=${firstMillis}ms complete=${SystemClock.elapsedRealtime()-started}ms frames=${frames.size}")
        assertEquals(240,frames.size)
        assertEquals(1,prefixSizes.first())
        assertTrue(prefixSizes.any { it in 2..239 })
        assertTrue(Color.red(frames.first().getPixel(80,80))<85)
        assertTrue(Color.red(frames.last().getPixel(80,80))>155)
        assertEquals(Bitmap.Config.RGB_565,frames.last().config)
    }

    @Test fun circleSequenceReopensWithoutDecodingTheOriginal() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"circle-frames-test-${newId()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getCacheDir()=root }
        val hash=digest("circle-fixture".toByteArray())
        val frameCount=CIRCLE_PREVIEW_FPS*CIRCLE_PREVIEW_MAX_SECONDS
        val frames=List(frameCount) { index ->
            val color=if(index%2==0) Color.RED else Color.BLUE
            Bitmap.createBitmap(160,160,Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        }
        try {
            val first=AttachmentCache(context)
            val prepared=first.loadCircleFrames(hash) { frames }
            assertEquals(frameCount,prepared.size)
            assertSame(prepared,first.loadCircleFrames(hash) { error("Replay must reuse its textures") })
            val reopened=AttachmentCache(context)
            val cached=reopened.loadCircleFrames(hash) { error("An existing sequence must not decode video again") }
            assertEquals(frameCount,cached.size)
            assertTrue(Color.red(cached[0].image.asAndroidBitmap().getPixel(cached[0].x+80,cached[0].y+80))>240)
            assertTrue(Color.blue(cached[1].image.asAndroidBitmap().getPixel(cached[1].x+80,cached[1].y+80))>240)
            assertTrue(reopened.sizes().first>0)
            reopened.clear()
            assertNull(reopened.peekCircleFrames(hash))
            assertEquals(0L,reopened.sizes().first)
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun decryptedCopiesSurviveReopeningAndExpireWithoutDeletingTheVault() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(app.cacheDir,"original-cache-test-${newId()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
            override fun getFilesDir() = File(root,"files").apply { mkdirs() }
        }
        try {
            val bytes="attachment fixture".toByteArray()
            val file=Attachment(newId(),"fixture.txt","text/plain",bytes.size,digest(bytes))
            val vault=EncryptedFiles(context)
            vault.write("file-fixture",bytes)
            var reads=0
            fun decrypt():ByteArray { reads++; return vault.read("file-fixture") }
            var cache=AttachmentCache(context)
            assertArrayEquals(bytes,cache.original("author",file,{24},{true},::decrypt))
            cache=AttachmentCache(context)
            assertArrayEquals(bytes,cache.original("author",file,{24},{true},::decrypt))
            assertEquals(1,reads)
            val copies=File(context.cacheDir,"attachment-previews/originals")
            assertTrue(copies.listFiles()!!.single().setLastModified(System.currentTimeMillis()-7_200_000))
            cache.prune(1,true)
            assertEquals(0L,cache.sizes().first)
            assertArrayEquals(bytes,cache.original("author",file,{24},{false},::decrypt))
            assertEquals(2,reads)
            assertEquals(0L,cache.sizes().first)
            cache.original("author",file,{24},{true},::decrypt)
            cache.clear(keepGifs=true)
            assertEquals(0L,cache.sizes().first)
            assertArrayEquals(bytes,vault.read("file-fixture"))
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun previewsSurviveRecreationAndClearPreservesOriginal() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(app.cacheDir,"preview-test-${newId()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
            override fun getFilesDir() = File(root,"files").apply { mkdirs() }
        }
        try {
            val bitmap = Bitmap.createBitmap(1000,800,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
            val bytes = ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it); it.toByteArray() }
            bitmap.recycle()
            val attachment = Attachment(newId(),"fixture.png","image/png",bytes.size,digest(bytes))
            val originals = EncryptedFiles(context)
            originals.write("file-fixture",bytes)
            val cache = AttachmentCache(context)
            var reads = 0
            cache.load("author",attachment,false) { reads++; originals.read("file-fixture") }
            assertEquals(1,reads)
            assertNotNull(cache.peek("author",attachment,false))
            cache.load("author",attachment,false) { error("Memory hit must not reread the original") }
            assertTrue(cache.sizes().first > 0)
            val recreated = AttachmentCache(context)
            assertEquals(720,recreated.load("author",attachment,false) { error("Disk hit must survive recreation") }.intrinsicWidth)
            recreated.clear()
            assertEquals(0L to 0L,recreated.sizes())
            assertNull(recreated.peek("author",attachment,false))
            assertArrayEquals(bytes,originals.read("file-fixture"))
            recreated.load("author",attachment,false) { reads++; originals.read("file-fixture") }
            assertEquals(2,reads)
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }
}
