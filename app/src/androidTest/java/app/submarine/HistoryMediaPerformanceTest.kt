package app.submarine

import android.content.ContextWrapper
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
import app.submarine.core.Event
import app.submarine.core.Message
import app.submarine.data.Repository
import app.submarine.ui.rememberScrolledBackdrop
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

class HistoryMediaPerformanceTest {
    @Test fun historyWindowPrependsPagesAndJumpsToAnOlderRow() {
        val keys=List(320) { "row-$it" }
        val id="pagination-test-${app.submarine.core.newId()}"
        lateinit var window:app.submarine.ui.HistoryWindow
        lateinit var list:androidx.compose.foundation.lazy.LazyListState
        lateinit var scope:kotlinx.coroutines.CoroutineScope
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val state=app.submarine.ui.rememberHistoryWindow(id,keys)
                val page=keys.subList(state.first,keys.size)
                val position=app.submarine.ui.rememberChatScrollPosition(id,page)
                val composerScope=androidx.compose.runtime.rememberCoroutineScope()
                androidx.compose.runtime.SideEffect {
                    window=state
                    list=position.list
                    scope=composerScope
                }
                app.submarine.ui.LoadOlderHistory(state,position.list)
                androidx.compose.foundation.lazy.LazyColumn(state=position.list) {
                    items(page.size,key={page[it]}) { androidx.compose.material3.Text(page[it]) }
                }
            } }
            SystemClock.sleep(500)
            var oldStart=0
            scenario.onActivity {
                oldStart=window.first
                assertTrue(oldStart>0)
                list.requestScrollToItem(0)
            }
            SystemClock.sleep(500)
            scenario.onActivity {
                assertTrue(window.first<oldStart)
                org.junit.Assert.assertEquals(oldStart,window.first+list.firstVisibleItemIndex)
                scope.launch { window.jump(list,7,keys.size) }
            }
            SystemClock.sleep(700)
            scenario.onActivity { org.junit.Assert.assertEquals(7,window.first+list.firstVisibleItemIndex) }
        }
    }

    @Test fun scrollColdCircleHistory() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val liveGlass=InstrumentationRegistry.getArguments().getString("liveGlass")!="false"
        val app=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"media-scroll-").toFile()
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=root
            override fun getCacheDir()=File(root,"cache").apply { mkdirs() }
        }
        val metricsThread=HandlerThread("Scroll frame metrics").apply { start() }
        try {
            val repo=Repository(context).also { it.load() }
            val source=ins.context.assets.open("circle-preview-24fps.mp4").use { it.readBytes() }
            val file=File(root,"fixture.mp4")
            val chat=repo.identity.id
            val messages=(0 until 12).map { index ->
                val free=ByteBuffer.allocate(12).putInt(12).putInt(0x66726565).putInt(index).array()
                file.writeBytes(source+free)
                val attachment=repo.importVideoCircle(file)
                val event=Event(chatId=chat,origin=chat,timestamp=1_000L+index,attachment=attachment)
                Message(event,"",false,false,true,false)
            }
            val times=ConcurrentLinkedQueue<Long>()
            val listener=Window.OnFrameMetricsAvailableListener { _,metrics,_ ->
                metrics.getMetric(FrameMetrics.TOTAL_DURATION).takeIf { it>0 }?.let(times::add)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var width=0
                var height=0
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    ChatScreen(repo,chat,null,messages,null,"",{},"",false,emptyList(),false,
                        back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},
                        replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},
                        deleteSelection={},editSelection={},menu={},open={},save={},info={},
                        sharedHistoryBackdrop=rememberScrolledBackdrop(liveGlass))
                } } }
                SystemClock.sleep(450)
                scenario.onActivity { activity ->
                    width=activity.window.decorView.width
                    height=activity.window.decorView.height
                    activity.window.addOnFrameMetricsAvailableListener(listener,Handler(metricsThread.looper))
                }
                assertTrue(width>0 && height>0)
                try {
                    repeat(5) { pass ->
                        val begin=SystemClock.uptimeMillis()
                        val x=width*.48f
                        val y=height*(if(pass<3) .29f else .69f)
                        val distance=height*.4f*(if(pass<3) 1f else -1f)
                        fun send(action:Int,position:Float) {
                            val touch=MotionEvent.obtain(begin,SystemClock.uptimeMillis(),action,x,position,0)
                            try { ins.uiAutomation.injectInputEvent(touch,false) } finally { touch.recycle() }
                        }
                        send(MotionEvent.ACTION_DOWN,y)
                        for(step in 1..24) {
                            SystemClock.sleep(15)
                            send(MotionEvent.ACTION_MOVE,y+distance*step/24)
                        }
                        send(MotionEvent.ACTION_UP,y+distance)
                        SystemClock.sleep(300)
                    }
                    SystemClock.sleep(250)
                } finally {
                    scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
                }
            }
            val sorted=times.sorted()
            assertTrue("No frames measured during scrolling",sorted.size>=30)
            val percentile=(kotlin.math.ceil(sorted.size*.90).toInt()-1).coerceIn(sorted.indices)
            android.util.Log.i("HistoryScrollBenchmark",
                "liveGlass=$liveGlass frames=${sorted.size} p90Ms=${sorted[percentile]/1_000_000.0} over32Ms=${sorted.count { it>32_000_000L }}")
        } finally {
            metricsThread.quitSafely()
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }
}
