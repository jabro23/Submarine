package app.submarine

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.followComposer
import app.submarine.ui.followGrowingTail
import app.submarine.ui.pendingIncomingRows
import app.submarine.ui.SendViewport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class ComposerViewportTest {
    @Test fun addingPhotoKeepsExistingAlbumComposed() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val first=app.submarine.core.PendingIncoming("chat","first","peer",attachment=true)
        val second=first.copy(id="second")
        val hints=mutableStateOf(listOf(first))
        val showing=java.util.concurrent.CountDownLatch(1)
        var starts=0
        var disposals=0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val hint=app.submarine.ui.rememberRowHandoff("album",first.id,hints.value,emptySet())
                app.submarine.ui.IncomingBubbleHandoff(hint) {
                    DisposableEffect(Unit) {
                        starts++
                        showing.countDown()
                        onDispose { disposals++ }
                    }
                    Text("Фото: ${hints.value.size}")
                }
            } }
            assertTrue(showing.await(5,java.util.concurrent.TimeUnit.SECONDS))
            for(next in listOf(listOf(first,second),listOf(second),emptyList())) {
                scenario.onActivity { hints.value=next }
                ins.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(1,starts)
                    assertEquals(0,disposals)
                }
            }
        }
    }

    @Test fun incomingRowsGrowAndKeepReadingPosition() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val hint=app.submarine.core.PendingIncoming("chat","incoming","peer",attachment=true)
        val loading=mutableStateOf(false)
        val received=mutableStateOf(false)
        lateinit var list:LazyListState
        val heights=mutableListOf<Int>()
        val measured=mutableListOf<Int>()
        val ready=java.util.concurrent.CountDownLatch(1)
        val follow=mutableStateOf(true)
        val scrollUp=mutableStateOf(false)
        val atHistory=java.util.concurrent.CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                list=rememberLazyListState()
                val rows=remember { List(80) { "row$it" } }
                val waiting=if(loading.value && !received.value) listOf(hint) else emptyList()
                val keys=if(received.value) rows+hint.id else rows
                val batch=app.submarine.ui.rememberAppendedTail("chat",keys,waiting) { it }
                LaunchedEffect(scrollUp.value) {
                    if(scrollUp.value) {
                        list.scrollToItem(20,12)
                        atHistory.countDown()
                    }
                }
                LaunchedEffect(keys.size,waiting.size) {
                    list.followGrowingTail(keys.size+waiting.size) { follow.value }
                }
                LazyColumn(Modifier.fillMaxSize(),state=list) {
                    items(rows,key={it}) { Text(it,Modifier.height(48.dp)) }
                    if(received.value) item(key=hint.id,contentType=app.submarine.ui.PENDING_INCOMING_ROW) {
                        app.submarine.ui.IncomingBubbleHandoff(hint) { Spacer(Modifier.height(236.dp)) }
                    }
                    pendingIncomingRows(waiting,batch,Modifier.onSizeChanged { measured.add(it.height) })
                    item { Spacer(Modifier.height(12.dp)) }
                }
                LaunchedEffect(list) {
                    list.scrollToItem(rows.size)
                    withFrameNanos { }
                    ready.countDown()
                    snapshotFlow { list.layoutInfo.visibleItemsInfo.firstOrNull { it.key==hint.id }?.size }
                        .collect { if(it!=null) heights.add(it) }
                }
            } }
            ins.waitForIdleSync()
            assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS))
            scenario.onActivity { loading.value=true }
            Thread.sleep(550)
            ins.waitForIdleSync()
            val initial=heights.last()
            assertTrue("Loading row needs intermediate heights: $heights, measured: $measured",heights.distinct().size>2)
            scenario.onActivity { received.value=true }
            Thread.sleep(550)
            ins.waitForIdleSync()
            assertTrue(heights.last()>initial)
            assertFalse(list.canScrollForward)
            assertTrue("No collapse during replacement: $heights",heights.dropWhile { it<initial }.all { it>=initial })
            scenario.onActivity { follow.value=false; scrollUp.value=true }
            assertTrue(atHistory.await(5,java.util.concurrent.TimeUnit.SECONDS))
            scenario.onActivity { received.value=false }
            Thread.sleep(450)
            ins.waitForIdleSync()
            assertEquals(20,list.firstVisibleItemIndex)
            assertEquals(12,list.firstVisibleItemScrollOffset)
        }
    }

    @Test fun panelResizeFollowsLastMessageAndKeepsHistoryPosition() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val panel=mutableIntStateOf(0)
        val hold=SendViewport()
        lateinit var list:LazyListState
        lateinit var scope:CoroutineScope
        var step=0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent {
                list=rememberLazyListState()
                scope=rememberCoroutineScope()
                step=with(LocalDensity.current){16.dp.roundToPx()}
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f).followComposer(list,hold=hold),state=list,contentPadding=PaddingValues(12.dp)) {
                        items(80) {Text("Сообщение "+it,Modifier.height(48.dp))}
                    }
                    Spacer(Modifier.height(panel.intValue.dp))
                }
            } }
            fun settle() {ins.waitForIdleSync();Thread.sleep(60);ins.waitForIdleSync()}
            settle()
            fun resize(height:Int) {scenario.onActivity {panel.intValue=height};settle()}
            scenario.onActivity {scope.launch {list.scrollToItem(79)}};settle()
            fun endGap():Int {
                val info=list.layoutInfo
                val last=info.visibleItemsInfo.last()
                assertEquals(79,last.index)
                return info.viewportEndOffset-info.afterContentPadding-last.offset-last.size
            }
            val gap=endGap()
            resize(128)
            val beforeSend=list.layoutInfo.viewportSize.height
            val lastOffset=list.layoutInfo.visibleItemsInfo.last().offset
            scenario.onActivity { hold.start(list,true) }
            resize(0)
            assertEquals(beforeSend,list.layoutInfo.viewportSize.height)
            assertEquals(lastOffset,list.layoutInfo.visibleItemsInfo.last().offset)
            scenario.onActivity { assertTrue(hold.finish()) }
            settle()
            assertTrue(list.layoutInfo.viewportSize.height>beforeSend)
            assertTrue(kotlin.math.abs(endGap()-gap)<=2)
            scenario.onActivity {
                hold.start(list,true)
                hold.interrupt()
                assertFalse(hold.finish())
                assertEquals(0,hold.height)
            }
            for(i in listOf(16,32,64,128,192,128,64,32,0)) {resize(i);assertTrue(kotlin.math.abs(endGap()-gap)<=2)}
            scenario.onActivity {scope.launch {list.scrollToItem(list.firstVisibleItemIndex,list.firstVisibleItemScrollOffset-step)}};settle()
            val near=endGap()
            assertTrue(near<0)
            for(i in listOf(32,64,32,0)) {resize(i);assertTrue(kotlin.math.abs(endGap()-near)<=2)}
            scenario.onActivity {scope.launch {list.scrollToItem(10,step)}};settle()
            for(i in listOf(32,128,64,0)) {resize(i);assertEquals(10,list.firstVisibleItemIndex);assertEquals(step,list.firstVisibleItemScrollOffset)}
        }
    }
}
