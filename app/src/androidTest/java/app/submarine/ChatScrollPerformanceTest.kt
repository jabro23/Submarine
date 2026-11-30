package app.submarine

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.data.EncryptedFiles
import app.submarine.net.digest
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.util.Collections

class ChatScrollPerformanceTest {
    @Test fun scrollTextHistory() = measureHistory(false)
    @Test fun scrollPhotoHistory() = measureHistory(true)
    private fun measureHistory(photos:Boolean) = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=File(app.cacheDir,"scroll-fixture-"+newId()).apply { mkdirs() }
        val chat=newId()
        var scrollKey=""
        val thread=HandlerThread("scroll-frame-sampler").apply { start() }
        val samples=Collections.synchronizedList(mutableListOf<Long>())
        val listener=Window.OnFrameMetricsAvailableListener { _,metrics,_ ->
            samples.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
        }
        try {
            val context=object:ContextWrapper(app) {
                override fun getFilesDir()=File(root,"files").apply { mkdirs() }
                override fun getCacheDir()=File(root,"cache").apply { mkdirs() }
            }
            val repo=Repository(context); repo.load()
            scrollKey=repo.identity.id+"/chat/"+chat
            val images=if(!photos) emptyList() else {
                val originals=EncryptedFiles(context)
                val bitmap=android.graphics.Bitmap.createBitmap(960,720,android.graphics.Bitmap.Config.ARGB_8888)
                try { (0 until 250).map { i ->
                    bitmap.eraseColor(android.graphics.Color.rgb(i,120,180))
                    val bytes=java.io.ByteArrayOutputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,82,it); it.toByteArray() }
                    val file=Attachment(newId(),"photo-$i.jpg","image/jpeg",bytes.size,digest(bytes))
                    originals.write("file-"+repo.identity.id+"-"+file.id,bytes)
                    file
                } } finally {bitmap.recycle()}
            }
            repo.mergeMinuteMessages(true)
            val rows=(0 until 1000).map { i ->
                val text=if(i%5==0) "Строка номер $i с переносом текста для проверки прокрутки." else "Сообщение $i"
                val file=if(photos && i%4==0) images[i/4] else null
                val e=Event(chatId=chat,origin=if(file!=null || i/12%2==0) repo.identity.id else chat,timestamp=1_000L*i+500,text=text,attachment=file)
                Message(e,text,false,false,true,false)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var x=0f; var y=0f; var height=0
                scenario.onActivity { a ->
                    a.setContent { MaterialTheme {
                        ChatScreen(repo,chat,null,rows,null,"",{},"",false,emptyList(),false,back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},deleteSelection={},editSelection={},menu={},open={},save={},info={})
                    } }
                    a.window.addOnFrameMetricsAvailableListener(listener,Handler(thread.looper))
                }
                SystemClock.sleep(1400)
                scenario.onActivity { a ->
                    val v=a.window.decorView
                    val loc=IntArray(2); v.getLocationOnScreen(loc)
                    x=loc[0]+v.width*.5f; y=loc[1]+v.height*.25f; height=v.height
                }
                samples.clear()
                repeat(10) {
                    val start=SystemClock.uptimeMillis()
                    for(step in 0..14) {
                        val action=when(step){0->MotionEvent.ACTION_DOWN;14->MotionEvent.ACTION_UP;else->MotionEvent.ACTION_MOVE}
                        val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,x,y+height*.45f*step/14f,0)
                        try {ins.sendPointerSync(event)} finally { event.recycle() }
                        SystemClock.sleep(12)
                    }
                    SystemClock.sleep(120)
                }
                scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
                val times=synchronized(samples) { samples.sorted() }
                check(times.size>=30) { "Недостаточно кадров для замера" }
                val p95=times[(times.size-1)*95/100]/1_000_000.0
                val median=times[times.size/2]/1_000_000.0
                ins.sendStatus(0,Bundle().apply { putString("stream"," photos=$photos frames=${times.size} medianMs=$median p95Ms=$p95\n") })
            }
        } finally {
            thread.quitSafely()
            app.getSharedPreferences("chat-scroll",Context.MODE_PRIVATE).edit().remove("$scrollKey.key").remove("$scrollKey.index").remove("$scrollKey.offset").apply()
            root.deleteRecursively()
        }
    }
}