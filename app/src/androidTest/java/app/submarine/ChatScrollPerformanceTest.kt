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
import app.submarine.data.HistoryStore
import app.submarine.net.digest
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections

class ChatScrollPerformanceTest {
    private enum class Fixture { TEXT, PHOTOS, CIRCLES }

    @Test fun scrollTextHistory() = measureHistory(Fixture.TEXT)
    @Test fun scrollPhotoHistory() = measureHistory(Fixture.PHOTOS)
    @Test fun scrollVideoCircleHistory() = measureHistory(Fixture.CIRCLES)

    @Test fun measureGroupWritesAtRetentionLimit() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"group-growth-").toFile()
        val local=object:ContextWrapper(context) { override fun getFilesDir()=root }
        val owner=newId()
        fun line(index:Int)=GroupLine(newId(),owner,"Owner","Тестовая строка $index",1_000L*index+500)
        var group=SubGroup(newId(),owner,"Group",setOf(owner),lines=List(1990,::line))
        val enqueue=mutableListOf<Double>()
        val evict=mutableListOf<Double>()
        try {
            val store=HistoryStore(local,EncryptedFiles(local))
            store.save(VaultState(groups=listOf(group)))
            for(index in 1990 until 2010) {
                group=group.copy(lines=(group.lines+line(index)).takeLast(2000))
                val state=VaultState(groups=listOf(group))
                val start=SystemClock.elapsedRealtimeNanos()
                store.save(state)
                val elapsed=(SystemClock.elapsedRealtimeNanos()-start)/1_000_000.0
                (if(index<2000) enqueue else evict).add(elapsed)
            }
            val saved=checkNotNull(HistoryStore(local,EncryptedFiles(local)).load()).groups.single()
            check(saved.lines.size==2000 && saved.lines.first().text=="Тестовая строка 10")
            ins.sendStatus(0,Bundle().apply { putString("stream",
                " groupAppendMs=${enqueue.sorted()[enqueue.size/2]} groupAppendAndEvictMs=${evict.sorted()[evict.size/2]}\n") })
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun measureEncryptedHistoryGrowth() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"history-growth-").toFile()
        val chats=List(10) { newId() }
        val self=newId()
        try {
            for(count in listOf(1_000,10_000,50_000)) {
                val local=object:ContextWrapper(context) {
                    override fun getFilesDir()=root.resolve("$count").apply { mkdirs() }
                }
                val events=List(count) { index ->
                    val chat=chats[index%chats.size]
                    Event(chatId=chat,origin=chat,text="Тестовое сообщение $index",timestamp=1_000L*index+500)
                }
                HistoryStore(local,EncryptedFiles(local)).save(VaultState(events=events))
                val store=HistoryStore(local,EncryptedFiles(local))
                val loadStart=SystemClock.elapsedRealtimeNanos()
                val snapshot=checkNotNull(store.load())
                val loadMs=(SystemClock.elapsedRealtimeNanos()-loadStart)/1_000_000.0
                val prepareStart=SystemClock.elapsedRealtimeNanos()
                val chat=chats.first()
                val timeline=chatTimeline(messages(snapshot,chat,self),snapshot.callHistory,chat)
                val prepareMs=(SystemClock.elapsedRealtimeNanos()-prepareStart)/1_000_000.0
                check(snapshot.events.size==count && timeline.size==count/chats.size)
                ins.sendStatus(0,Bundle().apply { putString("stream",
                    " events=$count chatRows=${timeline.size} decryptAndLoadMs=$loadMs prepareChatMs=$prepareMs\n") })
            }
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    private fun measureHistory(fixture:Fixture) = runBlocking {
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
            val originals=EncryptedFiles(context)
            val images=if(fixture!=Fixture.PHOTOS) emptyList() else {
                val bitmap=android.graphics.Bitmap.createBitmap(960,720,android.graphics.Bitmap.Config.ARGB_8888)
                try { (0 until 250).map { i ->
                    bitmap.eraseColor(android.graphics.Color.rgb(i,120,180))
                    val bytes=java.io.ByteArrayOutputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,82,it); it.toByteArray() }
                    val file=Attachment(newId(),"photo-$i.jpg","image/jpeg",bytes.size,digest(bytes))
                    originals.write("file-"+repo.identity.id+"-"+file.id,bytes)
                    file
                } } finally {bitmap.recycle()}
            }
            val circles=if(fixture!=Fixture.CIRCLES) emptyMap() else {
                val base=ins.context.assets.open("circle-preview-24fps.mp4").use { it.readBytes() }
                (900 until 1000).filter { it%3==0 || it==999 }.associateWith { index ->
                    val bytes=ByteBuffer.allocate(base.size+12).put(base).putInt(12)
                        .put("free".encodeToByteArray()).putInt(index).array()
                    Attachment(newId(),"circle-$index.mp4",VIDEO_CIRCLE_MIME,bytes.size,digest(bytes)).also {
                        originals.write("file-${repo.identity.id}-${it.id}",bytes)
                    }
                }
            }
            repo.mergeMinuteMessages(true)
            val rows=(0 until 1000).map { i ->
                val text=if(i%5==0) "Строка номер $i с переносом текста для проверки прокрутки." else "Сообщение $i"
                val file=if(fixture==Fixture.PHOTOS && i%4==0) images[i/4] else circles[i]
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
                    SystemClock.sleep(300)
                }
                scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
                val times=synchronized(samples) { samples.sorted() }
                check(times.size>=30) { "Недостаточно кадров для замера" }
                val p95=times[(times.size-1)*95/100]/1_000_000.0
                val median=times[times.size/2]/1_000_000.0
                ins.sendStatus(0,Bundle().apply { putString("stream"," fixture=$fixture frames=${times.size} medianMs=$median p95Ms=$p95\n") })
            }
        } finally {
            thread.quitSafely()
            app.getSharedPreferences("chat-scroll",Context.MODE_PRIVATE).edit().remove("$scrollKey.key").remove("$scrollKey.index").remove("$scrollKey.offset").apply()
            root.deleteRecursively()
        }
    }
}
