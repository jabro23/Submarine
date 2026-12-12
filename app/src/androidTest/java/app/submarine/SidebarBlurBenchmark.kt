package app.submarine

import android.app.UiAutomation
import android.content.ContextWrapper
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Invitation
import app.submarine.core.newId
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.ui.SubmarineTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

class SidebarBlurBenchmark {
    @Test fun comparesSharedBlurInTheListAndInTheSidebar() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT>=31)
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val automation=instrumentation.uiAutomation
        val display=checkNotNull(context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
        val initialRotation=display.rotation
        val autoRotation=Settings.System.getInt(context.contentResolver,Settings.System.ACCELEROMETER_ROTATION,0)==1
        val directory=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"sidebar-benchmark-").toFile()
        val alias="sidebar-benchmark-${newId()}"
        val recorder=HandlerThread("Sidebar frame recorder").apply { start() }
        val activeFrames=AtomicReference<ConcurrentLinkedQueue<Frame>?>()
        val listener=Window.OnFrameMetricsAvailableListener { _,metrics,_ ->
            val duration=metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline=metrics.getMetric(FrameMetrics.DEADLINE)
            if(metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME)==0L && duration>0 && deadline>0) {
                activeFrames.get()?.add(Frame(duration,deadline))
            }
        }
        try {
            val repo=Repository(object:ContextWrapper(context) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias))
            repo.load()
            repo.finishProfile("Sidebar benchmark","",null)
            repeat(60) { index ->
                val fingerprint=(index+1).toString(16).padStart(64,'0')
                repo.addPeer(Invitation(fingerprint=fingerprint,name="Benchmark contact ${index+1}",
                    hosts=listOf("127.0.0.1")),"127.0.0.1")
            }
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            val size=Point().also(display::getRealSize)
            val rotationDeadline=SystemClock.uptimeMillis()+6_000
            while(size.x<=size.y && SystemClock.uptimeMillis()<rotationDeadline) {
                SystemClock.sleep(100)
                display.getRealSize(size)
            }
            assertTrue("The display entered landscape",size.x>size.y)
            val wallpaperInPanel=mutableStateOf(true)
            val requested=mutableStateOf<String?>(repo.state.value.peers.first().id)
            val frames=mapOf(true to ConcurrentLinkedQueue<Frame>(),false to ConcurrentLinkedQueue<Frame>())
            val listState=LazyListState()
            lateinit var scrollScope:CoroutineScope

            suspend fun scroll(towardEnd:Boolean):Float {
                val distance=size.y*(if(towardEnd) .55f else -.55f)
                return scrollScope.async { listState.animateScrollBy(distance,tween(400,easing=LinearEasing)) }.await()
            }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        SubmarineTheme {
                            val scope=rememberCoroutineScope()
                            SideEffect { scrollScope=scope }
                            Submarine(repo,(activity.application as SubmarineApp).transport,requested.value,null,
                                invitationHandled={},handledChat={requested.value=null},
                                sidebarWallpaperInPanel=wallpaperInPanel.value,sidebarScrollState=listState)
                        }
                    }
                    activity.window.addOnFrameMetricsAvailableListener(listener,Handler(recorder.looper))
                }
                try {
                    val deadline=SystemClock.uptimeMillis()+12_000
                    while(requested.value!=null && SystemClock.uptimeMillis()<deadline) SystemClock.sleep(100)
                    assertTrue("The benchmark fixture reached the conversation screen",requested.value==null)
                    SystemClock.sleep(600)
                    val viewportDeadline=SystemClock.uptimeMillis()+8_000
                    while(listState.layoutInfo.totalItemsCount<60 && SystemClock.uptimeMillis()<viewportDeadline) {
                        SystemClock.sleep(120)
                    }
                    assertTrue("The contact list is visible",listState.layoutInfo.totalItemsCount>=60)
                    for(inPanel in listOf(true,false,false,true)) {
                        assertTrue(automation.rootInActiveWindow?.packageName==context.packageName)
                        scenario.onActivity { wallpaperInPanel.value=inPanel }
                        SystemClock.sleep(500)
                        scrollScope.async { listState.scrollToItem(0) }.await()
                        assertTrue("The contact list moved during warm-up",scroll(towardEnd=true)>size.y/3)
                        scroll(towardEnd=false)
                        activeFrames.set(frames.getValue(inPanel))
                        repeat(4) {
                            assertTrue("The contact list moved during measurement",scroll(towardEnd=true)>size.y/3)
                            scroll(towardEnd=false)
                        }
                        activeFrames.set(null)
                    }
                } finally {
                    activeFrames.set(null)
                    scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
                }
            }
            for((inPanel,samples) in frames) {
                val duration=samples.map { it.duration }.sorted()
                assertTrue("Not enough frames for the sidebar comparison",duration.size>=60)
                val p95=duration[(duration.lastIndex*.95).toInt()]/1_000_000.0
                val missed=samples.count { it.duration>it.deadline }
                val variant=if(inPanel) "sidebar" else "contact list"
                instrumentation.sendStatus(2,Bundle().apply {
                    putString("stream","\nShared blur inside $variant, ${samples.size} frames, p95 ${"%.2f".format(java.util.Locale.ROOT,p95)} ms, $missed missed deadlines\n")
                })
            }
        } finally {
            recorder.quitSafely()
            automation.setRotation(initialRotation)
            if(autoRotation) automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            check(directory.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            directory.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    private data class Frame(val duration:Long,val deadline:Long)
}
