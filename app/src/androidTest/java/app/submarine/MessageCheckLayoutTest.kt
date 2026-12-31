package app.submarine

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import app.submarine.ui.LocalMessageTextRight
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.MessageBubbleContent
import org.junit.Assert.*
import org.junit.Test

class MessageCheckLayoutTest {
    @Test fun circleTimeAndHeightStayFixedWithReactionsOnBothSides() {
        val mine=mutableStateOf(false)
        val large=mutableStateOf(false)
        val reacting=mutableStateOf(false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                CompositionLocalProvider(app.submarine.ui.LocalLargeReactions provides large.value,
                    app.submarine.ui.LocalSeparateReactions provides !large.value) {
                    val reactions: (@androidx.compose.runtime.Composable () -> Unit)? = if(reacting.value) {
                        { app.submarine.ui.ReactionList(mapOf("peer" to "👍"),{it}) {} }
                    } else null
                    app.submarine.ui.MessageReactionLayout(mine.value,reactions,inline=true) { inline ->
                        MessageBubbleContent(Modifier.fillMaxWidth().semantics { contentDescription="circle" },
                            6.dp,"12:34",if(mine.value) "доставлено" else null,"Галочки",
                            mine=mine.value,floatingMetadata=true,reactions=inline) {
                            androidx.compose.foundation.layout.Box(Modifier.size(120.dp))
                        }
                    }
                }
            } } }
            for(outgoing in listOf(false,true)) {
                for(big in listOf(false,true)) {
                    scenario.onActivity { mine.value=outgoing; large.value=big; reacting.value=false }
                    Thread.sleep(450)
                    val initial=bounds("circle").height()
                    val timeBefore=bounds("12:34")
                    scenario.onActivity { reacting.value=true }
                    Thread.sleep(550)
                    val time=bounds("12:34")
                    val emoji=bounds("👍")
                    assertTrue(kotlin.math.abs(time.centerY()-emoji.centerY())<=2)
                    assertEquals(outgoing,emoji.right<time.left)
                    assertEquals(timeBefore, time)
                    assertEquals(initial,bounds("circle").height())
                    scenario.onActivity { reacting.value=false }
                    Thread.sleep(450)
                    assertEquals(initial,bounds("circle").height())
                    assertEquals(timeBefore,bounds("12:34"))
                }
            }
        }
    }

    @Test fun separateReactionsAnimateBothDimensionsWithoutResizingMessage() {
        val reactions=mutableStateOf("")
        val heights=mutableListOf<Int>()
        val widths=mutableListOf<Int>()
        val bubbleSizes=mutableSetOf<androidx.compose.ui.unit.IntSize>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                CompositionLocalProvider(app.submarine.ui.LocalSeparateReactions provides true) {
                    androidx.compose.foundation.layout.Box(Modifier.onSizeChanged { heights.add(it.height) }) {
                        val choices=reactions.value
                        val row:(@androidx.compose.runtime.Composable ()->Unit)?=if(choices.isEmpty()) null else {
                            { androidx.compose.foundation.layout.Box(Modifier.onSizeChanged { widths.add(it.width) }) {
                                app.submarine.ui.ReactionList(mapOf("self" to choices),{it}) {}
                            } }
                        }
                        app.submarine.ui.MessageReactionLayout(true,row) {
                            androidx.compose.foundation.layout.Spacer(Modifier.size(180.dp,48.dp).onSizeChanged { bubbleSizes.add(it) })
                        }
                    }
                }
            } } }
            Thread.sleep(400)
            for((index,choices) in listOf("👍","👍 ❤️","👍","").withIndex()) {
                scenario.onActivity { heights.clear(); widths.clear(); reactions.value=choices }
                Thread.sleep(500)
                scenario.onActivity {
                    val frames=if(index==1 || index==2) widths else heights
                    assertTrue("Expected intermediate sizes for $choices: $frames",frames.distinct().size>2)
                    assertEquals(1,bubbleSizes.size)
                }
            }
        }
    }

    @Test fun otherUnreadBadgeAppearsWithoutChangingBackButtonSize() {
        val unread=mutableStateOf(0)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                app.submarine.ui.ConversationBackBadge(unread.value,true) {
                    androidx.compose.foundation.layout.Box(Modifier.size(48.dp).semantics { contentDescription="back-button" },contentAlignment=Alignment.Center) { Text("‹") }
                }
            } } }
            val initial=bounds("back-button")
            scenario.onActivity { unread.value=3 }
            Thread.sleep(400)
            assertTrue(bounds("Непрочитанные сообщения в других диалогах: 3").width()>0)
            assertEquals(initial,bounds("back-button"))
            scenario.onActivity { unread.value=0 }
            val ui=InstrumentationRegistry.getInstrumentation().uiAutomation
            val disappeared=(0 until 25).any {
                if(find(ui.rootInActiveWindow,"Непрочитанные сообщения в других диалогах: 3")==null) true
                else { Thread.sleep(60); false }
            }
            assertTrue("The unread counter must disappear after the animation",disappeared)
        }
    }

    @Test fun groupedOutgoingBubbleKeepsSizeWhenRouteAppears() {
        val marker=mutableStateOf<app.submarine.ui.MessageTransportMarker?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                MessageBubbleContent(Modifier.semantics { contentDescription="joined-transport-bubble" },3.dp,"12:34",
                    "доставлено","Пузырьки",mine=true,showFooterTime=false,transport=marker.value) {
                    Text("тест")
                }
            } } }
            val before=bounds("joined-transport-bubble")
            scenario.onActivity { marker.value=app.submarine.ui.MessageTransportMarker.YGGDRASIL }
            Thread.sleep(400)
            val after=bounds("joined-transport-bubble")
            val root=InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            for(label in listOf("12:34","через Yggdrasil","доставлено")) {
                assertTrue("Unexpected $label",find(root,label)==null)
            }
            assertEquals(before.width(),after.width())
            assertEquals(before.height(),after.height())
        }
    }

    @Test fun mixedRoutesAppearOnceInSendOrderAtEndOfRun() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                val disk=app.submarine.ui.MessageTransportMarker.YANDEX
                val tree=app.submarine.ui.MessageTransportMarker.YGGDRASIL
                val direct=app.submarine.ui.MessageTransportMarker.DIRECT
                MessageBubbleContent(Modifier,3.dp,"12:34","доставлено","Пузырьки",mine=true,
                    transport=direct,transportHistory=listOf(disk,tree,disk,direct)) {
                    Text("тест")
                }
            } } }
            val icons=listOf("через Яндекс Диск","через Yggdrasil","Прямая передача","12:34")
            icons.map(::bounds).zipWithNext().forEach { (first,next) -> assertTrue(first.right<=next.left) }
        }
    }

    @Test fun routeIconStaysBesideClockOnWideBubble() {
        val edited=mutableStateOf(false)
        val mode=mutableStateOf("Расширенный")
        val marker=mutableStateOf<app.submarine.ui.MessageTransportMarker?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.CenterEnd) {
                    MessageBubbleContent(Modifier.semantics { contentDescription="wide-delivery-bubble" },4.dp,"12:34",
                        "на Диске",mode.value,edited=edited.value,transport=marker.value) {
                        androidx.compose.foundation.layout.Spacer(Modifier.size(250.dp,40.dp))
                    }
                }
            } } }
            val initial=bounds("wide-delivery-bubble")
            scenario.onActivity { marker.value=app.submarine.ui.MessageTransportMarker.YANDEX }
            Thread.sleep(350)
            val disk=bounds("через Яндекс Диск")
            val bubble=bounds("wide-delivery-bubble")
            assertTrue(disk.left>bubble.centerX() && disk.right<=bounds("12:34").left)
            assertEquals(initial.width(),bubble.width())
            assertTrue(bounds("12:34").right>disk.right)
            scenario.onActivity { edited.value=true }
            Thread.sleep(350)
            val ins=InstrumentationRegistry.getInstrumentation()
            fun visibleEditText(node:AccessibilityNodeInfo?):Boolean {
                if(node==null) return false
                if(node.text?.toString()=="Изменено") return true
                return (0 until node.childCount).any { visibleEditText(node.getChild(it)) }
            }
            assertFalse(visibleEditText(ins.uiAutomation.rootInActiveWindow))
            assertTrue(bounds("Изменено").width()>0)
            scenario.onActivity { mode.value="Галочки" }
            Thread.sleep(350)
            assertFalse(visibleEditText(ins.uiAutomation.rootInActiveWindow))
            assertTrue(bounds("Изменено").width()>0)
        }
    }

    @Test fun changingTheJoinedBubbleWidthDoesNotReflowTheMessage() {
        val runWidth=androidx.compose.runtime.mutableIntStateOf(0)
        val measurements=java.util.concurrent.LinkedBlockingQueue<Int>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box(Modifier.widthIn(max=270.dp)) {
                    MessageBubbleContent(Modifier,4.dp,"22:14",null,"Галочки",runWidth=runWidth.intValue) {
                        Text("К концу дня тоже сухость почувствовал",onTextLayout={measurements.offer(it.lineCount)})
                    }
                }
            } } }
            val initial=checkNotNull(measurements.poll(5,java.util.concurrent.TimeUnit.SECONDS))
            scenario.onActivity { runWidth.intValue=95 }
            Thread.sleep(350)
            assertTrue(measurements.all { it==initial })
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun localAlbumStatusFitsOnceAtLargeFontSize() = kotlinx.coroutines.runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(),"saved-album").toFile()
        val context=object:android.content.ContextWrapper(ins.targetContext) { override fun getFilesDir()=root }
        try {
            val repo=app.submarine.data.Repository(context).also { it.load() }
            val photos=List(2) {
                val event=app.submarine.core.Event(chatId=repo.identity.id,origin=repo.identity.id,albumId="album")
                app.submarine.core.Message(event,"",false,false,false,false)
            }
            val view=java.util.concurrent.CompletableFuture<android.view.View>()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    val rootView=androidx.compose.ui.platform.LocalView.current
                    androidx.compose.runtime.SideEffect { view.complete(rootView) }
                    val density=androidx.compose.ui.platform.LocalDensity.current
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density,2f)) {
                        androidx.compose.foundation.layout.Box(Modifier.size(150.dp,240.dp)) {
                            app.submarine.ui.AlbumBubble(repo,photos,true,{},{},{},{},mode="Расширенный")
                        }
                    }
                } } }
                val composeView=view.get(5,java.util.concurrent.TimeUnit.SECONDS) as androidx.compose.ui.node.RootForTest
                val results=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                for(attempt in 0 until 40) {
                    Thread.sleep(100)
                    scenario.onActivity {
                        results.clear()
                        fun inspect(node:SemanticsNode) {
                            if(node.config.getOrNull(SemanticsProperties.Text)?.any { it.text=="локально" }==true) {
                                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                            }
                            node.children.forEach(::inspect)
                        }
                        inspect(composeView.semanticsOwner.rootSemanticsNode)
                    }
                    if(results.size==1) break
                }
                assertEquals(1,results.size)
                assertTrue("Local status must fit: $results",results.all { !it.hasVisualOverflow })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun expandedAlbumHasSharedStatusAndOneClock() = kotlinx.coroutines.runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(),"album-layout").toFile()
        val context=object:android.content.ContextWrapper(ins.targetContext) { override fun getFilesDir()=root }
        try {
            val repo=app.submarine.data.Repository(context).also { it.load() }
            val time=System.currentTimeMillis()
            val photo=app.submarine.core.Attachment(app.submarine.core.newId(),"first.jpg","image/jpeg",1,"a".repeat(64))
            val first=app.submarine.core.Event(chatId="peer",origin=repo.identity.id,timestamp=time,albumId="album",
                text="Первое",attachment=photo)
            val a=app.submarine.core.Message(first,first.text,false,false,true,true)
            val second=photo.copy(id=app.submarine.core.newId(),name="second.jpg",sha256="b".repeat(64))
            val b=a.copy(base=first.copy(id=app.submarine.core.newId(),timestamp=time+60000,attachment=second),
                text="",delivered=false,read=false)
            val reacted=mutableStateOf(false)
            val separate=mutableStateOf(true)
            val narrow=mutableStateOf(false)
            val captionText=mutableStateOf(first.text)
            val formatter=java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    val density=androidx.compose.ui.platform.LocalDensity.current
                    CompositionLocalProvider(
                        app.submarine.ui.LocalSeparateReactions provides separate.value,
                        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density,1.8f)
                    ) {
                        val edited=captionText.value!=first.text
                        val reactions=if(reacted.value) mapOf("peer" to "👍") else emptyMap()
                        val caption=a.copy(text=captionText.value,edited=edited,textEdited=edited,reactions=reactions)
                        app.submarine.ui.AlbumBubble(repo,listOf(caption,b.copy(reactions=reactions)),false,
                            {},{},{},{},mode=if(narrow.value) "Расширенный" else "Галочки",
                            modifier=Modifier.widthIn(max=if(narrow.value) 135.dp else 290.dp)
                                .semantics { contentDescription="album" },commonDelivery="в очереди")
                    }
                } } }
                val queued=bounds("в очереди")
                val caption=bounds("Первое")
                val clock=bounds(formatter.format(java.util.Date(time)))
                assertTrue("The status must follow the caption: status=$queued caption=$caption",queued.centerY()>caption.centerY())
                assertTrue("The clock is below the caption: caption=$caption clock=$clock",clock.centerY()>caption.centerY())
                for(mode in listOf(true,false)) {
                    scenario.onActivity { separate.value=mode }
                    Thread.sleep(400)
                    val before=bounds("album")
                    val timeBefore=bounds(formatter.format(java.util.Date(time)))
                    scenario.onActivity { reacted.value=true }
                    Thread.sleep(500)
                    assertEquals(timeBefore,bounds(formatter.format(java.util.Date(time))))
                    val emoji=bounds("👍")
                    if(mode) assertTrue(emoji.top>=timeBefore.bottom)
                    else {
                        assertTrue(emoji.right<timeBefore.left)
                        assertTrue(kotlin.math.abs(emoji.centerY()-timeBefore.centerY())<=2)
                        assertEquals(before.height(),bounds("album").height())
                    }
                    scenario.onActivity { reacted.value=false }
                    Thread.sleep(500)
                    assertEquals(before,bounds("album"))
                    assertNull(find(ins.uiAutomation.rootInActiveWindow,"👍"))
                }
                scenario.onActivity { narrow.value=true }
                Thread.sleep(400)
                val narrowHeight=bounds("album").height()
                scenario.onActivity { reacted.value=true }
                Thread.sleep(500)
                assertTrue(bounds("👍").top>=bounds(formatter.format(java.util.Date(time))).bottom)
                assertTrue(bounds("album").height()>narrowHeight)
                scenario.onActivity { reacted.value=false; narrow.value=false }
                Thread.sleep(500)
                assertNull(find(ins.uiAutomation.rootInActiveWindow,formatter.format(java.util.Date(time+60000))))
                scenario.onActivity { captionText.value="Новая подпись" }
                val editedCaption=bounds("Новая подпись")
                val editedMarker=bounds("Изменено")
                assertTrue("The edit marker belongs to the shared caption: caption=$editedCaption marker=$editedMarker",
                    editedMarker.centerY()>editedCaption.centerY())
                scenario.onActivity { captionText.value="" }
                Thread.sleep(350)
                assertTrue(bounds("Изменено").right<=bounds("в очереди").left)
            }
        } finally { root.deleteRecursively() }
    }
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun clockTracksBubbleEdgeThroughoutReactionResize() {
        val reacted=mutableStateOf(false)
        val frames=mutableListOf<Pair<Int,Int>>()
        fun SemanticsNode.locate(match:(SemanticsNode)->Boolean):SemanticsNode? {
            if(match(this)) return this
            return children.firstNotNullOfOrNull { it.locate(match) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                val view=androidx.compose.ui.platform.LocalView.current
                androidx.compose.runtime.DisposableEffect(view) {
                    val listener=android.view.ViewTreeObserver.OnPreDrawListener {
                        val tree=(view as androidx.compose.ui.node.RootForTest).semanticsOwner.rootSemanticsNode
                        val bubble=tree.locate { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("bubble-frame")==true }?.boundsInRoot
                        val clock=tree.locate { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text=="21:50" }==true }?.boundsInRoot
                        if(bubble!=null && clock!=null) frames.add(bubble.width.toInt() to (bubble.right-clock.right).toInt())
                        true
                    }
                    view.viewTreeObserver.addOnPreDrawListener(listener)
                    onDispose { view.viewTreeObserver.removeOnPreDrawListener(listener) }
                }
                androidx.compose.foundation.layout.Box {
                    MessageBubbleContent(Modifier.semantics { contentDescription="bubble-frame" },4.dp,"21:50","доставлено","Расширенный",
                        reactions=if(reacted.value) { { androidx.compose.foundation.layout.Spacer(Modifier.size(240.dp,18.dp)) } } else null) { Text("ок") }
                }
            } } }
            Thread.sleep(800)
            for(next in listOf(true,false)) {
                scenario.onActivity { frames.clear(); reacted.value=next }
                Thread.sleep(450)
                scenario.onActivity {
                    assertEquals("Reactions should keep the original bubble width",1,frames.map { it.first }.distinct().size)
                    assertTrue("Clock inset changed independently of the bubble: $frames",frames.maxOf { it.second }-frames.minOf { it.second }<=1)
                }
            }
        }
    }

    @Test fun narrowIncomingBubbleExpandsWithReactions() {
        val choices=mutableStateOf("👍")
        var width=0
        var viewport=0
        var height=0
        var overflow=0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                val view=androidx.compose.ui.platform.LocalView.current
                androidx.compose.runtime.DisposableEffect(view) {
                    fun read(node:SemanticsNode) {
                        val range=node.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
                        if(range!=null) {
                            viewport=node.boundsInRoot.width.toInt()
                            height=node.boundsInRoot.height.toInt()
                            overflow=range.maxValue().toInt()
                        } else node.children.forEach(::read)
                    }
                    val listener=android.view.ViewTreeObserver.OnPreDrawListener {
                        read((view as androidx.compose.ui.node.RootForTest).semanticsOwner.rootSemanticsNode)
                        true
                    }
                    view.viewTreeObserver.addOnPreDrawListener(listener)
                    onDispose { view.viewTreeObserver.removeOnPreDrawListener(listener) }
                }
                androidx.compose.foundation.layout.Box(Modifier.widthIn(max=180.dp).onSizeChanged { width=it.width }) {
                    MessageBubbleContent(Modifier,4.dp,"12:34",null,"",mine=false,reactions={
                        app.submarine.ui.ReactionList(mapOf("self" to choices.value),{it}) {}
                    }) { Text("ок") }
                }
            } } }
            Thread.sleep(800)
            val one=scenario.withActivityValue { width }
            val limit=Math.round(180*InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density)
            for(count in listOf(1,2,4,6,12,6,4,2,1)) {
                scenario.onActivity { choices.value=app.submarine.core.reactionChoices.take(count).joinToString(" ") }
                Thread.sleep(700)
                scenario.onActivity {
                    android.util.Log.i("ReactionMeasure","count=$count width=$width viewport=$viewport height=$height overflow=$overflow limit=$limit")
                    assertTrue(viewport>0 && height>0)
                    if(width<limit-1) assertEquals(0,overflow)
                    if(count==12) assertTrue(overflow>0)
                }
            }
            scenario.onActivity { choices.value=app.submarine.core.reactionChoices.take(6).joinToString(" ") }
            Thread.sleep(550)
            val several=scenario.withActivityValue { width }
            assertTrue("One reaction $one, six $several",several>one)
            scenario.onActivity { choices.value=app.submarine.core.reactionChoices.joinToString(" ") }
            Thread.sleep(550)
            val cap=scenario.withActivityValue { width }
            assertTrue(cap>=several && cap<=Math.round(180*InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density))
            scenario.onActivity { choices.value="👍" }
            Thread.sleep(550)
            assertEquals(one,scenario.withActivityValue { width })
        }
    }

    private fun ActivityScenario<MainActivity>.withActivityValue(read:()->Int):Int {
        var value=0
        onActivity { value=read() }
        return value
    }

    @Test fun editedBubbleAnimatesBothGrowthAndShrinkage() {
        val lines=mutableStateOf(1)
        val heights=java.util.concurrent.CopyOnWriteArrayList<Int>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box(Modifier.onSizeChanged { heights.add(it.height) }) {
                    MessageBubbleContent(Modifier,4.dp,"12:34",null,"",edited=true) {
                        Text(List(lines.value) { "Строка" }.joinToString("\n"))
                    }
                }
            } } }
            val instrumentation=InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            repeat(40) { if(heights.isEmpty()) Thread.sleep(50) }
            assertTrue("Initial layout missing",heights.isNotEmpty())
            Thread.sleep(300)
            for(count in listOf(5,1)) {
                scenario.onActivity { heights.clear(); lines.value=count }
                Thread.sleep(550)
                val frames=heights.distinct()
                assertTrue("Expected intermediate heights for $count lines: $frames",frames.size>=2)
                assertEquals(count==5,frames.last()>frames.first())
            }
        }
    }
    private fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.text?.toString()==label || node.contentDescription?.toString()==label) return node
            for(i in 0 until node.childCount) find(node.getChild(i),label)?.let {return it}
            return null
        }
    private fun bounds(label:String):Rect {
            val instrumentation=InstrumentationRegistry.getInstrumentation()
            repeat(30) {
                if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                find(instrumentation.uiAutomation.rootInActiveWindow,label)?.let {return Rect().also(it::getBoundsInScreen)}
                Thread.sleep(100)
            }
            error("Missing $label")
        }
    @Test fun interactiveBubbleKeepsWidthWithManyReactions() {
        val reacted=mutableStateOf(false)
        var size=androidx.compose.ui.unit.IntSize.Zero
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box {
                    MessageBubbleContent(Modifier.onSizeChanged { size=it },4.dp,"21:50",null,"",mine=false,
                        reactionsBelowMedia=true,reactions=if(reacted.value) { { app.submarine.ui.ReactionList(mapOf("self" to app.submarine.core.reactionChoices.joinToString(" ")),{it}) {} } } else null) {
                        androidx.compose.foundation.layout.Spacer(Modifier.size(90.dp))
                    }
                }
            } } }
            val deadline=android.os.SystemClock.uptimeMillis()+3000
            while(scenario.withActivityValue { size.height }==0 && android.os.SystemClock.uptimeMillis()<deadline) Thread.sleep(16)
            val initialWidth=scenario.withActivityValue { size.width }
            val initialHeight=scenario.withActivityValue { size.height }
            assertTrue(initialHeight>0)
            scenario.onActivity { reacted.value=true }
            Thread.sleep(550)
            scenario.onActivity {
                assertEquals(initialWidth,size.width)
                assertTrue("Card must grow beneath its content: $initialHeight -> $size",size.height>initialHeight)
            }
        }
    }

    @Test fun gifReactionsShareFooterWhenSpaceAllows() {
        val reacted=mutableStateOf(false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                androidx.compose.foundation.layout.Box { MessageBubbleContent(Modifier.semantics { contentDescription="gif-bubble" },3.dp,"21:50",null,"",mine=false,
                    reactionsBelowMedia=true,reactions=if(reacted.value) { {Text("👍")} } else null) {
                    androidx.compose.foundation.layout.Spacer(Modifier.size(180.dp))
                } }
            } } }
            val clock=bounds("21:50")
            val bubble=bounds("gif-bubble")
            scenario.onActivity { reacted.value=true }
            Thread.sleep(450)
            val emoji=bounds("👍")
            val density=InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
            assertTrue(emoji.right<bounds("21:50").left)
            assertTrue(kotlin.math.abs(emoji.centerY()-bounds("21:50").centerY())<=density)
            assertEquals(bubble.width(),bounds("gif-bubble").width())
            scenario.onActivity { reacted.value=false }
            Thread.sleep(450)
            assertEquals(clock,bounds("21:50")); assertEquals(bubble,bounds("gif-bubble"))
        }
    }

    @Test fun extendedStatusPrecedesClockAndOutgoingReactionsUseSeparateRow() {
        val status=mutableStateOf<String?>(null)
        val reacting=mutableStateOf(false)
        val right=mutableStateOf(false)
        val mode=mutableStateOf("Галочки")
        val route=mutableStateOf<app.submarine.ui.MessageTransportMarker?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme {
                CompositionLocalProvider(LocalMessageTextRight provides right.value) {
                androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.CenterEnd) {
                    MessageBubbleContent(Modifier.semantics {contentDescription="bubble"},6.dp,"12:34",status.value,mode.value,mine=true,transport=route.value,reactions=if(reacting.value) { { app.submarine.ui.ReactionList(mapOf("peer" to "👍","self" to "👍"),{it}) {} } } else null) {Text("я")}
                }
            } } } }
            var width=bounds("bubble").width()
            var previousX:Int?=null
            for(label in listOf("в очереди","на Диске","доставлено","прочитано")) {
                scenario.onActivity {status.value=label}
                Thread.sleep(400)
                val mark=bounds(label)
                val time=bounds("12:34")
                val currentWidth=bounds("bubble").width()
                if(previousX!=null) assertEquals(width,currentWidth)
                width=currentWidth
                val bubble=bounds("bubble")
                assertTrue(mark.left>=bubble.left && mark.right<=bubble.right)
                assertTrue(mark.left>=time.right)
                previousX?.let { old -> assertEquals(old,time.left) }
                previousX=time.left
                assertTrue(kotlin.math.abs(mark.centerY()-time.centerY())<=1)
            }
            val left=bounds("я")
            scenario.onActivity { right.value=true }; Thread.sleep(350)
            val aligned=bounds("я")
            assertTrue(aligned.left>left.left)
            assertEquals(left.width(),aligned.width())
            assertEquals(width,bounds("bubble").width())
            scenario.onActivity { mode.value="Расширенный"; status.value="на Диске" }
            Thread.sleep(400)
            val textBubble=bounds("bubble")
            val shortTime=bounds("12:34")
            scenario.onActivity {right.value=false}
            Thread.sleep(200)
            assertTrue(bounds("я").left<shortTime.left)
            val widths=mutableSetOf<Int>()
            for(label in listOf("в очереди","доставлено","прочитано","на Диске")) {
                scenario.onActivity {status.value=label}
                Thread.sleep(350)
                val bubble=bounds("bubble")
                val time=bounds("12:34")
                widths+=bubble.width()
                assertEquals(textBubble.right,bubble.right)
                assertEquals(shortTime.right,time.right)
                assertTrue(bounds(label).right<=bounds("·").left && bounds("·").right<=time.left)
            }
            assertEquals("Extended status width must remain stable",1,widths.size)
            scenario.onActivity { status.value=null }
            Thread.sleep(350)
            assertEquals(textBubble.width(),bounds("bubble").width())
            scenario.onActivity { status.value="на Диске" }
            Thread.sleep(350)
            scenario.onActivity { route.value=app.submarine.ui.MessageTransportMarker.YGGDRASIL }
            Thread.sleep(400)
            assertEquals(textBubble.width(),bounds("bubble").width())
            scenario.onActivity { route.value=null }
            Thread.sleep(350)
            assertEquals(textBubble.width(),bounds("bubble").width())
            val bodyBefore=bounds("я")
            val heightBefore=bounds("bubble").height()
            scenario.onActivity { reacting.value=true }
            Thread.sleep(400)
            val reaction=bounds("👍")
            assertTrue(reaction.right<=bounds("2").left)
            assertTrue(heightBefore<bounds("bubble").height())
            assertEquals(bodyBefore.top,bounds("я").top)
            val clock=bounds("12:34")
            assertEquals(shortTime.right,clock.right)
            assertTrue("clock=$clock reaction target=$reaction",reaction.centerY()>clock.centerY() && reaction.centerX()<clock.left)
        }
    }
}
