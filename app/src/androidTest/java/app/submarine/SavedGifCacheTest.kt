package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.net.digest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SavedGifCacheTest {
    @Test fun keepRemoveAndClearSavedGifs() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"gif-test-"+newId()).apply {mkdirs()}
        val context=object:ContextWrapper(ins.targetContext){
            override fun getFilesDir()=File(root,"files").apply {mkdirs()}
            override fun getCacheDir()=File(root,"cache").apply {mkdirs()}
        }
        try {
            val repo=Repository(context); repo.load()
            val cache=repo.attachmentCache
            val bytes=ins.context.assets.open("preview-animation.gif").use {it.readBytes()}
            val hash=digest(bytes)
            cache.saveGif(bytes); cache.saveGif(bytes)
            assertEquals(listOf(hash),cache.savedGifs())
            cache.clear(keepGifs=true)
            val item=repo.attachSavedGif(hash)
            assertArrayEquals(bytes,repo.attachmentBytes(repo.identity.id,item))
            cache.removeGif(hash); assertTrue(cache.savedGifs().isEmpty())
            cache.saveGif(bytes); cache.clear(keepGifs=false); assertTrue(cache.savedGifs().isEmpty())
            assertArrayEquals(bytes,repo.attachmentBytes(repo.identity.id,item))
        } finally {check(root.canonicalFile.parentFile==ins.targetContext.cacheDir.canonicalFile); root.deleteRecursively()}
    }
}
