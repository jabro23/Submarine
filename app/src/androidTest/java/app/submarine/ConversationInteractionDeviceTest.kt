package app.submarine

import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.LinkState
import app.submarine.net.InternetLinkDetails
import app.submarine.net.NetworkStatus
import app.submarine.net.ProbeResult
import app.submarine.net.ServiceAccess
import app.submarine.ui.ImageViewer
import app.submarine.ui.ReplySwipeMotion
import app.submarine.ui.replySwipe
import app.submarine.ui.replySwipeHistory
import app.submarine.ui.ReactionList
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ConversationInteractionDeviceTest {
    @Test fun reactionStripKeepsSwipesEvenAtItsEdge() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val replied=AtomicInteger()
        val tapped=AtomicInteger()
        val motion=ReplySwipeMotion(historyManaged=true)
        val textPoint=AtomicReference<Offset>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize().replySwipeHistory(motion),contentAlignment=Alignment.Center) {
                            Column(Modifier.width(64.dp).replySwipe(false,{ replied.incrementAndGet() },motion)) {
                                Box(Modifier.fillMaxWidth().height(40.dp).onGloballyPositioned {
                                    textPoint.set(it.localToScreen(Offset(10f,10f)))
                                }) { androidx.compose.material3.Text("OK") }
                                ReactionList(mapOf("self" to app.submarine.core.reactionChoices.take(6).joinToString(" ")),
                                    {it},replyMotion=motion) { tapped.incrementAndGet() }
                            }
                        }
                    }
                }
            }
            Thread.sleep(1300)
            var start=Offset.Zero
            var distance=0f
            scenario.onActivity { activity ->
                val strip=motion.reactionStrips.values.single()
                start=strip.localToScreen(Offset(strip.size.width/2f,strip.size.height/2f))
                distance=activity.resources.displayMetrics.xdpi/25.4f*5f+30f
            }
            fun swipe(point:Offset,delta:Float) {
                val time=SystemClock.uptimeMillis()
                fun send(action:Int,x:Float) {
                    val touch=MotionEvent.obtain(time,SystemClock.uptimeMillis(),action,x,point.y,0)
                    try { instrumentation.sendPointerSync(touch) } finally { touch.recycle() }
                }
                send(MotionEvent.ACTION_DOWN,point.x)
                repeat(6) { send(MotionEvent.ACTION_MOVE,point.x+delta*(it+1)/6f); Thread.sleep(20) }
                send(MotionEvent.ACTION_UP,point.x+delta)
                instrumentation.waitForIdleSync()
            }
            swipe(start,distance)
            swipe(start,-distance)
            swipe(start,distance)
            assertEquals(0,replied.get())
            assertEquals(0,tapped.get())
            swipe(checkNotNull(textPoint.get()),distance)
            assertEquals(1,replied.get())
        }
    }

    @Test fun arrivingPhotoKeepsTheCurrentViewerPage() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val pages=mutableStateOf(listOf(1))
        val displayed=AtomicInteger()
        val currentCompositions=AtomicInteger()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        ImageViewer(pages.value,0,{it},{},title={"Photo"},subtitle={""},actions={_,_->emptyList()},info={}) {
                            photo,visible,_,_,_ ->
                            if(visible) {
                                DisposableEffect(photo) {
                                    currentCompositions.incrementAndGet()
                                    onDispose {}
                                }
                                SideEffect { displayed.set(photo) }
                            }
                            Box(Modifier.fillMaxSize().background(Color.Green))
                        }
                    }
                }
            }
            repeat(50) { if(displayed.get()==0) Thread.sleep(100) }
            assertEquals(1,displayed.get())
            val compositions=currentCompositions.get()
            scenario.onActivity { pages.value=listOf(1,2) }
            instrumentation.waitForIdleSync()
            Thread.sleep(400)
            assertEquals(1,displayed.get())
            assertEquals(compositions,currentCompositions.get())
        }
    }

    @Test fun directSessionNotificationLastsWhileTheLinkIsActive() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext.applicationContext as SubmarineApp
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        val peer="foreground-service-fixture"
        fun awaitNotice(visible:Boolean) {
            repeat(60) {
                if(manager.activeNotifications.any { it.id==3105 }==visible) return
                Thread.sleep(100)
            }
            fail("Expected direct notice=$visible, service active=${BackgroundConnection.directServiceActive.value}, link=${app.transport.links.value[peer]}")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            repeat(60) { if(!app.repository.ready.value) Thread.sleep(100) }
            val network=app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork
            checkNotNull(network) { "A device network is required for this fixture" }
            val initialReachability=BackgroundConnection.reachability.value
            scenario.onActivity {
                BackgroundConnection.reachability.value=NetworkStatus(ServiceAccess.GOOGLE,ProbeResult(true),network=network,generation=Long.MAX_VALUE)
                check(!BackgroundConnection.enabled(app))
                app.transport.links.value=mapOf(peer to LinkState(
                    connected=true,detail="WebRTC",internetDetails=InternetLinkDetails("udp",false,20)))
            }
            try {
                awaitNotice(true)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                awaitNotice(true)
                assertTrue(app.transport.links.value[peer]?.connected==true)
            } finally {
                app.transport.links.value=emptyMap()
                BackgroundConnection.reachability.value=initialReachability
                awaitNotice(false)
            }
        }
    }

    @Test fun groupedReplyTracksTheTouchedMessageAndWaitsForRelease() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val point=AtomicReference<Offset>()
        val sibling=AtomicReference<androidx.compose.ui.layout.LayoutCoordinates>()
        val replied=AtomicInteger()
        var threshold=0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                threshold=(activity.resources.displayMetrics.xdpi/25.4f*5f).toInt()
                activity.setContent {
                    val motion=remember { ReplySwipeMotion() }
                    MaterialTheme {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            Column {
                                repeat(2) { row ->
                                    Box(Modifier.size(180.dp,56.dp)
                                        .replySwipe(false,{ replied.set(row+1) },motion,"joined")
                                        .background(if(row==0) Color.Blue else Color.Green)
                                        .onGloballyPositioned { coordinates ->
                                            val center=coordinates.localToScreen(Offset(20f,20f))
                                            if(row==0) sibling.set(coordinates) else point.set(center)
                                        })
                                }
                            }
                        }
                    }
                }
            }
            repeat(30) { if(point.get()==null) Thread.sleep(100) }
            val start=checkNotNull(point.get())
            fun siblingX():Float {
                var x=0f
                instrumentation.runOnMainSync { x=sibling.get().localToScreen(Offset.Zero).x }
                return x
            }
            val before=siblingX()
            fun gesture(distance:Int,whileHeld:()->Unit) {
                val time=SystemClock.uptimeMillis()
                fun event(action:Int,x:Float) {
                    val touch=MotionEvent.obtain(time,SystemClock.uptimeMillis(),action,x,start.y,0)
                    try { instrumentation.sendPointerSync(touch) } finally { touch.recycle() }
                }
                event(MotionEvent.ACTION_DOWN,start.x)
                repeat(6) { step ->
                    event(MotionEvent.ACTION_MOVE,start.x+distance*(step+1)/6f)
                    Thread.sleep(20)
                }
                whileHeld()
                event(MotionEvent.ACTION_UP,start.x+distance)
            }
            gesture(threshold/2) { assertEquals(0,replied.get()) }
            assertEquals(0,replied.get())
            Thread.sleep(250)
            gesture(threshold+24) {
                assertEquals(0,replied.get())
                assertTrue(siblingX()>before+threshold/2)
            }
            instrumentation.waitForIdleSync()
            assertEquals(2,replied.get())
        }
    }
}
