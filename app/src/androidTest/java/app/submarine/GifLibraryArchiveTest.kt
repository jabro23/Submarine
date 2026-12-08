package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Attachment
import app.submarine.data.AttachmentCache
import app.submarine.net.digest
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class GifLibraryArchiveTest {
    @Test fun importMergesValidatedImagesAndDoesNotResetUsage() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val preferences=context.getSharedPreferences("gif-library-archive-test",0)
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"gif-test-").toFile()
        fun cache(name:String)=AttachmentCache(object:ContextWrapper(context) {
            override fun getCacheDir()=File(root,name).apply { mkdirs() }
            override fun getSharedPreferences(name:String,mode:Int)=preferences
        })
        fun image(color:Int)=ByteArrayOutputStream().use { out ->
            val bitmap=Bitmap.createBitmap(3,3,Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            bitmap.compress(Bitmap.CompressFormat.JPEG,90,out)
            bitmap.recycle()
            out.toByteArray()
        }
        try {
            val existing=image(android.graphics.Color.RED)
            val added=instrumentation.context.assets.open("loop.gif").use { it.readBytes() }
            val shared=cache("source")
            val current=cache("destination")
            assertTrue(current.saveGif(existing))
            val hash=digest(existing)
            current.recordGifSend(listOf(Attachment("local","GIF.gif","image/jpeg",existing.size,hash)))
            assertTrue(shared.saveGif(existing))
            assertTrue(shared.saveGif(added))
            val archive=ByteArrayOutputStream().also { shared.exportGifLibrary(it) { _,_-> } }.toByteArray()
            assertEquals(1,current.importGifLibrary(archive.inputStream()) { _,_-> })
            assertEquals(0,current.importGifLibrary(archive.inputStream()) { _,_-> })
            assertEquals(listOf(hash,digest(added)),current.savedGifs())
            val damaged=ZipInputStream(archive.inputStream()).use { input ->
                ByteArrayOutputStream().also { out ->
                    java.util.zip.ZipOutputStream(out).use { zip ->
                        while(true) {
                            val entry=input.nextEntry ?: break
                            if(entry.name=="complete") break
                            zip.putNextEntry(java.util.zip.ZipEntry(entry.name))
                            input.copyTo(zip)
                            zip.closeEntry()
                        }
                    }
                }.toByteArray()
            }
            val empty=cache("empty")
            assertTrue(runCatching { empty.importGifLibrary(damaged.inputStream()) { _,_-> } }.isFailure)
            assertTrue(empty.savedGifs().isEmpty())
        } finally {
            root.deleteRecursively()
            preferences.edit().clear().commit()
        }
    }
}
