package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Attachment
import app.submarine.core.newId
import app.submarine.data.AttachmentCache
import app.submarine.data.EncryptedFiles
import app.submarine.net.digest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class AttachmentCacheTest {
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
