package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import app.submarine.net.digest
import app.submarine.ui.MediaViewer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AlbumPagingTest {
    @Test fun swipeForwardAndBackSelectsTheDisplayedPhoto() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"pager-"+newId()).apply {mkdirs()}
        val context=object:ContextWrapper(ins.targetContext){override fun getFilesDir()=root}
        try {
            val repo=Repository(context); repo.load()
            for(color in listOf(android.graphics.Color.BLUE,android.graphics.Color.GREEN)) {
                val bitmap=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(color)
                val bytes=ByteArrayOutputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it); it.toByteArray()}
                bitmap.recycle()
                val f=Attachment(newId(),"sample.png","image/png",bytes.size,digest(bytes))
                EncryptedFiles(context).write("file-"+repo.identity.id+"-"+f.id,bytes)
                repo.send(repo.identity.id,"",attachment=f)
            }
            val pages=messages(repo.state.value,repo.identity.id,repo.identity.id)
            val current=mutableStateOf(pages.first())
            val arrived=listOf(CountDownLatch(1),CountDownLatch(1))
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                screen.onActivity { activity -> activity.setContent {
                    MaterialTheme { MediaViewer(repo,current.value,{}, {}, {},album=pages,onPage={
                        current.value=it; arrived[pages.indexOf(it)].countDown()
                    }) }
                } }
                Thread.sleep(850)
                val d=context.resources.displayMetrics
                fun swipe(left:Boolean) {
                    val down=android.os.SystemClock.uptimeMillis()
                    for(i in 0..12) {
                        val fraction=i/12f
                        val x=d.widthPixels*(if(left) .8f-.6f*fraction else .2f+.6f*fraction)
                        val e=MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),when(i){0->0;12->1;else->2},x,d.heightPixels*.5f,0)
                        ins.sendPointerSync(e); e.recycle(); Thread.sleep(18)
                    }
                }
                swipe(true); assertTrue("Next photo",arrived[1].await(4,TimeUnit.SECONDS))
                swipe(false); assertTrue("Previous photo",arrived[0].await(4,TimeUnit.SECONDS))
            }
        } finally {check(root.canonicalFile.parentFile==ins.targetContext.cacheDir.canonicalFile); root.deleteRecursively()}
    }
}
