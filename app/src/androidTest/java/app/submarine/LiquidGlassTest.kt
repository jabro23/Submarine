package app.submarine

import androidx.compose.ui.graphics.graphicsLayer

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.GlassStyle
import app.submarine.core.GlassHighlight
import app.submarine.data.AttachmentTooLarge
import app.submarine.core.Attachment
import app.submarine.core.VIDEO_CIRCLE_MIME
import app.submarine.core.newId
import app.submarine.core.VideoPortholeStyle
import app.submarine.ui.HeldCircleHost
import app.submarine.ui.ImportFeedback
import app.submarine.ui.Release
import app.submarine.ui.UpdatePrompt
import app.submarine.ui.UpdateReleaseDialog
import app.submarine.ui.CircleScrollSelection
import app.submarine.ui.ChatMeasurements
import app.submarine.ui.JoinedBubble
import app.submarine.ui.MinuteRow
import app.submarine.ui.reportCircleScrollTarget
import app.submarine.ui.trackCircleScrollSelection
import app.submarine.ui.LoadedWallpaper
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.LocalCardBackdrop
import app.submarine.ui.LocalGlassStyle
import app.submarine.ui.LocalGlassOutline
import app.submarine.ui.LocalGlassHighlight
import app.submarine.ui.LocalBlurMessageBubbles
import app.submarine.ui.LocalJoinedMessageBackdrop
import app.submarine.ui.LocalScrolledBackdrop
import app.submarine.ui.MessageBubbleContent
import app.submarine.ui.SceneWallpaper
import app.submarine.ui.WallpaperBackdrop
import app.submarine.ui.VideoCircleControls
import app.submarine.ui.VideoCircleRecording
import app.submarine.ui.VideoPorthole
import app.submarine.ui.VideoCircleThumbnail
import app.submarine.ui.SubmarineTheme
import app.submarine.ui.cardBackdrop
import app.submarine.ui.captureScrolledBackdrop
import app.submarine.ui.drawScrolledBackdrop
import app.submarine.ui.messageBackdrop
import app.submarine.ui.placeBackdropOverscroll
import app.submarine.ui.recordJoinedMessageBackdrop
import app.submarine.ui.rememberBackdropOverscroll
import app.submarine.ui.rememberCircleAutoplay
import app.submarine.ui.rememberJoinedMessageBackdrop
import app.submarine.ui.rememberScrolledBackdrop
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File

class LiquidGlassTest {
    @Test fun commonClockIsStableBeforeAndAfterRowsAreMeasured() {
        val measurements=ChatMeasurements()
        val rows=listOf(MinuteRow("a","author",60_001,false,80),MinuteRow("b","author",60_002,false,85),
            MinuteRow("c","author",60_003,false,270))
        val runs=measurements.minute(rows)
        val expected=listOf(0..1,0..1,null)
        assertEquals(expected,runs.value.map { it?.rows })
        measurements.natural["a"]=160
        measurements.natural["b"]=175
        measurements.natural["c"]=560
        assertEquals(expected,runs.value.map { it?.rows })
        assertEquals(175,runs.value[0]?.width)
    }

    @Test fun cachedMessageRunsReuseLayoutAndRespondToWidthChanges() {
        val measurements=ChatMeasurements()
        val rows=listOf(MinuteRow("a","author",60_001,false),MinuteRow("b","author",60_002,false))
        measurements.natural["a"]=180
        measurements.natural["b"]=180
        val cached=measurements.minute(rows)
        assertSame(cached,measurements.minute(rows.map { it.copy() }))
        assertEquals(0..1,cached.value[0]?.rows)
        measurements.natural["a"]=190
        assertEquals(190,cached.value[0]?.width)
        assertEquals(null,measurements.minute(listOf(rows[0],rows[1].copy(author="different"))).value[0])
    }

    @Test fun verticalSwipeGivesPriorityToTheCircleUnderTheFinger() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val playing=java.util.concurrent.atomic.AtomicReference<String?>()
        val second=java.util.concurrent.atomic.AtomicReference<Offset>()
        val taps=java.util.concurrent.atomic.AtomicInteger()
        val height=java.util.concurrent.atomic.AtomicInteger()
        val selection=CircleScrollSelection()
        fun await(expected:String) {
            val until=SystemClock.elapsedRealtime()+3_000
            while(playing.get()!=expected && SystemClock.elapsedRealtime()<until) SystemClock.sleep(25)
            assertEquals(expected,playing.get())
        }
        fun gesture(drag:Boolean) {
            val point=checkNotNull(second.get())
            val down=SystemClock.uptimeMillis()
            fun send(action:Int,dy:Float) {
                val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,point.x,point.y+dy,0)
                try {
                    event.source=InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(ins.uiAutomation.injectInputEvent(event,true))
                } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN,0f)
            val dy=if(drag) -height.get()*.15f else 0f
            if(drag) for(step in 1..4) {
                SystemClock.sleep(40)
                send(MotionEvent.ACTION_MOVE,dy*step/4)
            }
            SystemClock.sleep(80)
            send(MotionEvent.ACTION_UP,dy)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val list=rememberLazyListState()
                val active=rememberCircleAutoplay(list,setOf("first","second"),null,false,selection)
                SideEffect { playing.set(active) }
                Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                    LazyColumn(Modifier.size(200.dp,280.dp).trackCircleScrollSelection(selection),state=list) {
                        items(3,key={ listOf("first","second","other")[it] }) { index ->
                            val id=listOf("first","second","other")[index]
                            Box(Modifier.fillMaxWidth().height(150.dp)
                                .clickable { taps.incrementAndGet() }.onGloballyPositioned {
                                    if(index==1) {
                                        second.set(it.localToScreen(Offset(it.size.width*.85f,it.size.height*.33f)))
                                        height.set(it.size.height)
                                    }
                                }) {
                                Box(Modifier.size(100.dp).reportCircleScrollTarget(selection,id))
                            }
                        }
                    }
                }
            } }
            await("first")
            gesture(drag=false)
            ins.waitForIdleSync()
            assertEquals(1,taps.get())
            assertEquals(null,selection.request)
            await("first")
            gesture(drag=true)
            await("second")
            assertEquals("second",selection.request?.item)
            assertEquals(1,taps.get())
        }
    }

    @Test fun smallScrollKeepsThePlayingCircleUntilAnotherTakesOver() {
        val scrollBy=mutableStateOf(0)
        val playing=java.util.concurrent.atomic.AtomicReference<String?>()
        val smallScrollStates=java.util.concurrent.ConcurrentLinkedQueue<String>()
        val ins=InstrumentationRegistry.getInstrumentation()
        fun await(expected:String) {
            val until=SystemClock.elapsedRealtime()+3_000
            while(playing.get()!=expected && SystemClock.elapsedRealtime()<until) SystemClock.sleep(30)
            org.junit.Assert.assertEquals(expected,playing.get())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val list=rememberLazyListState()
                val active=rememberCircleAutoplay(list,setOf("first","second","third"),null,false)
                val scrollDp=scrollBy.value
                val pixels=with(LocalDensity.current) { scrollDp.dp.toPx() }
                SideEffect {
                    playing.set(active)
                    if(scrollDp==24) smallScrollStates.add(active.orEmpty())
                }
                LaunchedEffect(scrollDp) {
                    if(scrollDp!=0) list.animateScrollBy(pixels)
                }
                LazyColumn(Modifier.size(200.dp,280.dp),state=list) {
                    items(3,key={ listOf("first","second","third")[it] }) { Box(Modifier.size(200.dp,205.dp)) }
                }
            } }
            await("first")
            scenario.onActivity { scrollBy.value=24 }
            SystemClock.sleep(550)
            ins.waitForIdleSync()
            assertTrue(smallScrollStates.isNotEmpty() && smallScrollStates.all { it=="first" })
            scenario.onActivity { scrollBy.value=200 }
            await("second")
        }
    }

    @Test fun newTailCircleTakesPriorityAndRecordingStopsIt() {
        val tail=mutableStateOf(false)
        val recording=mutableStateOf(false)
        val playing=java.util.concurrent.atomic.AtomicReference<String?>()
        fun await(expected:String?) {
            val until=SystemClock.elapsedRealtime()+3_000
            while(playing.get()!=expected && SystemClock.elapsedRealtime()<until) SystemClock.sleep(30)
            org.junit.Assert.assertEquals(expected,playing.get())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val list=rememberLazyListState()
                val ids=if(tail.value) setOf("older","new") else setOf("older")
                val active=rememberCircleAutoplay(list,ids,"new".takeIf { tail.value },recording.value)
                SideEffect { playing.set(active) }
                LazyColumn(Modifier.size(200.dp,280.dp),state=list) {
                    item(key="older") { Box(Modifier.size(200.dp,205.dp)) }
                    if(tail.value) item(key="new") { Box(Modifier.size(200.dp,72.dp)) }
                }
            } }
            await("older")
            scenario.onActivity { tail.value=true }
            await("new")
            scenario.onActivity { recording.value=true }
            await(null)
            scenario.onActivity { recording.value=false }
            await("new")
        }
    }

    @Test fun cachedCircleFramesContinueDuringScrollAndPauseForRecording() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val root=File(context.cacheDir,"circle-scroll-${newId()}").apply { mkdirs() }
        val repo=app.submarine.data.Repository(object:android.content.ContextWrapper(context) {
            override fun getCacheDir()=File(root,"cache").apply { mkdirs() }
            override fun getFilesDir()=File(root,"files").apply { mkdirs() }
        })
        val hash=app.submarine.net.digest("circle scroll fixture".encodeToByteArray())
        val file=Attachment(newId(),"fixture.mp4",VIDEO_CIRCLE_MIME,1,hash)
        val scrolling=mutableStateOf(false)
        val recording=mutableStateOf(false)
        val visible=mutableStateOf(true)
        val mediaReady=mutableStateOf(false)
        val point=java.util.concurrent.atomic.AtomicReference(Offset.Zero)
        val samples=listOf(Color.RED,Color.BLUE,Color.GREEN).map { color ->
            Bitmap.createBitmap(160,160,Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        }
        val frames=List(72) { samples[it/24] }
        fun sample(xDp:Float=0f,yDp:Float=0f):Int {
            val screen=ins.uiAutomation.takeScreenshot()
            val p=point.get()
            val density=context.resources.displayMetrics.density
            return try { screen.getPixel((p.x+xDp*density).toInt(),(p.y+yDp*density).toInt()) }
            finally { screen.recycle() }
        }
        try {
            runBlocking { repo.load(); repo.attachmentCache.loadCircleFrames(hash) { frames } }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        CompositionLocalProvider(app.submarine.ui.LocalPauseAttachmentAnimations provides recording.value,
                            app.submarine.ui.LocalHistoryMediaReady provides mediaReady.value) {
                            Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black),contentAlignment=Alignment.Center) {
                                MessageBubbleContent(Modifier.padding(vertical=8.dp),spacing=4.dp,
                                    timestamp="12:00",delivery=null,mode="Галочки",floatingMetadata=true) {
                                    VideoCircleThumbnail(repo,repo.identity.id,file,Modifier.onGloballyPositioned {
                                        point.set(it.localToScreen(Offset(it.size.width/2f,it.size.height/2f)))
                                    },visible=visible.value,onLongPress=null,open={},messageId=null,bubbleVisits=null,scrolling=scrolling.value)
                                }
                            }
                        }
                    }
                } }
                SystemClock.sleep(1300)
                assertTrue("The cached poster remains visible during the transition",Color.red(sample())>220)
                val touchStart=SystemClock.uptimeMillis()
                val center=point.get()
                val density=context.resources.displayMetrics.density
                fun press(action:Int) {
                    val event=android.view.MotionEvent.obtain(touchStart,SystemClock.uptimeMillis(),action,
                        center.x+58f*density,center.y+54f*density,0)
                    try { ins.sendPointerSync(event) } finally { event.recycle() }
                }
                val corner=sample(76f,76f)
                val inside=sample(58f,54f)
                press(android.view.MotionEvent.ACTION_DOWN)
                try {
                    SystemClock.sleep(250)
                    assertEquals("Press feedback stays inside the porthole",corner,sample(76f,76f))
                    assertNotEquals("A press still highlights the porthole",inside,sample(58f,54f))
                } finally {
                    press(android.view.MotionEvent.ACTION_CANCEL)
                }
                scenario.onActivity { mediaReady.value=true }
                SystemClock.sleep(450)
                assertTrue(Color.red(sample())>220)
                assertTrue("The expanded rim remains visible on the left",Color.green(sample(-90f,0f))>35)
                assertTrue("The expanded rim remains visible on the right",Color.green(sample(90f,0f))>35)
                assertTrue("The expanded rim remains visible above",Color.green(sample(0f,-90f))>35)
                scenario.onActivity { scrolling.value=true }
                SystemClock.sleep(750)
                assertTrue(Color.blue(sample())>220)
                scenario.onActivity { scrolling.value=false; recording.value=true }
                SystemClock.sleep(1300)
                assertTrue(Color.blue(sample())>220)
                scenario.onActivity { recording.value=false }
                SystemClock.sleep(2400)
                assertTrue(Color.green(sample())>220)
                SystemClock.sleep(650)
                assertTrue(Color.green(sample())>220)
                scenario.onActivity { visible.value=false }
                SystemClock.sleep(120)
                scenario.onActivity { visible.value=true }
                SystemClock.sleep(450)
                assertTrue(Color.red(sample())>220)
            }
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun expandedCircleClipsPressFeedbackAndKeepsCloseButtonReachable() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"circle-press-").toFile()
        val local=object:android.content.ContextWrapper(context) {
            override fun getFilesDir()=root
            override fun getCacheDir()=root
        }
        val repo=app.submarine.data.Repository(local)
        val bytes=ins.context.assets.open("circle-preview-24fps.mp4").use { it.readBytes() }
        val file=Attachment(newId(),"circle.mp4",VIDEO_CIRCLE_MIME,bytes.size,app.submarine.net.digest(bytes))
        val owner=repo.identity.id
        val event=app.submarine.core.Event(chatId=owner,origin=owner,attachment=file)
        val message=app.submarine.core.Message(event,"",false,false,true,false)
        val closed=java.util.concurrent.atomic.AtomicBoolean(false)
        fun find(node:android.view.accessibility.AccessibilityNodeInfo?,label:String):android.view.accessibility.AccessibilityNodeInfo? {
            if(node==null || node.contentDescription?.toString()==label) return node
            for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
            return null
        }
        fun awaitLabel(label:String)=checkNotNull((1..25).firstNotNullOfOrNull {
            SystemClock.sleep(80)
            if(Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
            find(ins.uiAutomation.rootInActiveWindow,label)
        },{label})
        try {
            app.submarine.data.EncryptedFiles(local).write("file-$owner-${file.id}",bytes)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                            app.submarine.ui.VideoAttachmentPlayer(repo,message,{closed.set(true)},{},{})
                        }
                    }
                } }
                awaitLabel("Пауза")
                SystemClock.sleep(450)
                val bounds=android.graphics.Rect().also(awaitLabel("Пауза")::getBoundsInScreen)
                assertTrue("The expanded player must have a visible viewport: $bounds",bounds.width()>100 && bounds.height()>100)
                val visibleFrame=(1..15).any {
                    SystemClock.sleep(100)
                    val screen=ins.uiAutomation.takeScreenshot()
                    try {
                        (-3..3).any { row -> (-3..3).any { column ->
                            val pixel=screen.getPixel(bounds.centerX()+column*bounds.width()/10,
                                bounds.centerY()+row*bounds.height()/10)
                            pixel and 0xffffff != 0
                        } }
                    } finally { screen.recycle() }
                }
                assertTrue("No visible video frame inside the expanded circle",visibleFrame)
                val x=bounds.exactCenterX()-bounds.width()*.30f
                val y=bounds.exactCenterY()+bounds.height()*.30f
                val cornerX=(bounds.exactCenterX()-bounds.width()*.43f).toInt()
                val cornerY=(bounds.exactCenterY()+bounds.height()*.43f).toInt()
                fun corner():Int {
                    val screen=ins.uiAutomation.takeScreenshot()
                    return try { screen.getPixel(cornerX,cornerY) } finally { screen.recycle() }
                }
                val before=corner()
                val started=SystemClock.uptimeMillis()
                fun press(action:Int) {
                    val touch=android.view.MotionEvent.obtain(started,SystemClock.uptimeMillis(),action,x,y,0)
                    try { ins.sendPointerSync(touch) } finally { touch.recycle() }
                }
                press(android.view.MotionEvent.ACTION_DOWN)
                try {
                    SystemClock.sleep(250)
                    assertEquals(before,corner())
                } finally {
                    press(android.view.MotionEvent.ACTION_UP)
                }
                awaitLabel("Воспроизвести видеокружок")
                val closeLabel=context.getString(R.string.ui_close_the_video_circle)
                var button=awaitLabel(closeLabel)
                while(!button.isClickable) button=checkNotNull(button.parent)
                assertTrue(button.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                SystemClock.sleep(400)
                assertTrue(closed.get())
            }
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun videoPortholeFollowsTheSelectedPalette() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val palette=mutableStateOf("blue")
        val point=java.util.concurrent.atomic.AtomicReference(Offset.Zero)
        fun rim():Int {
            val screen=ins.uiAutomation.takeScreenshot()
            val p=point.get()
            return try { screen.getPixel(p.x.toInt(),p.y.toInt()) } finally { screen.recycle() }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                SubmarineTheme(dark=true,palette=palette.value) {
                    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                        VideoPorthole(VideoPortholeStyle.MATTE,Modifier.size(120.dp).onGloballyPositioned {
                            point.set(it.localToScreen(Offset(it.size.width*.95f,it.size.height*.5f)))
                        })
                    }
                }
            } }
            SystemClock.sleep(450)
            val blue=rim()
            scenario.onActivity { palette.value="rose" }
            SystemClock.sleep(300)
            val coral=rim()
            assertTrue(Color.red(coral)>Color.red(blue)+15)
            assertTrue(Color.blue(blue)>Color.blue(coral)+15)
        }
    }

    @Test fun reactionBackdropSoftensFineDetailsWhileStillShowingTheScene() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val stronger=mutableStateOf(false)
        val center=java.util.concurrent.atomic.AtomicReference(Offset.Zero)
        fun sample():IntArray {
            val screen=ins.uiAutomation.takeScreenshot()
            val p=center.get()
            return try { IntArray(112) { x -> Color.red(screen.getPixel(p.x.toInt()-56+x,p.y.toInt())) } }
            finally { screen.recycle() }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                CompositionLocalProvider(LocalBlurRadius provides 6f,LocalGlassStyle provides GlassStyle.STRONG) {
                    val content=rememberScrolledBackdrop(enabled=true)
                    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                        Canvas(Modifier.fillMaxSize().captureScrolledBackdrop(content)) {
                            drawRect(androidx.compose.ui.graphics.Color.Black)
                            for(x in 0 until size.width.toInt() step 28) {
                                drawRect(androidx.compose.ui.graphics.Color.White,Offset(x.toFloat(),0f),Size(14f,size.height))
                            }
                        }
                        Box(Modifier.size(176.dp,78.dp).drawScrolledBackdrop(content,RoundedCornerShape(24.dp),
                            minimumBlur=if(stronger.value) 10.dp else 0.dp).onGloballyPositioned {
                            center.set(it.localToScreen(Offset(it.size.width/2f,it.size.height/2f)))
                        })
                    }
                }
            } }
            SystemClock.sleep(650)
            val standard=sample()
            scenario.onActivity { stronger.value=true }
            SystemClock.sleep(350)
            val softened=sample()
            val before=standard.max()-standard.min()
            val after=softened.max()-softened.min()
            assertTrue("Backdrop contrast $before → $after",after<before*.65f)
            assertTrue("The scene should remain visible",softened.average() in 60.0..195.0)
        }
    }

    @Test fun theFloatingGlassSamplesContentAsItMovesBeyondBothScrollEdges() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val wallpaper=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val effect=java.util.concurrent.atomic.AtomicReference<OverscrollEffect>()
        val samplePoint=java.util.concurrent.atomic.AtomicReference(Offset.Zero)
        fun red():Int {
            val screen=ins.uiAutomation.takeScreenshot()
            val point=samplePoint.get()
            return try { Color.red(screen.getPixel(point.x.toInt(),point.y.toInt())) } finally { screen.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                    val wallpaperBackdrop=remember { WallpaperBackdrop() }
                    CompositionLocalProvider(LocalCardBackdrop provides wallpaperBackdrop,
                        LocalBlurRadius provides 6f,LocalGlassStyle provides GlassStyle.STRONG) {
                        val content=rememberScrolledBackdrop()
                        val overscroll=checkNotNull(rememberBackdropOverscroll(content))
                        SideEffect { effect.set(overscroll) }
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=wallpaperBackdrop)
                            Box(Modifier.fillMaxSize().placeBackdropOverscroll(overscroll).captureScrolledBackdrop(content),
                                contentAlignment=Alignment.Center) {
                                Box(Modifier.size(width=150.dp,height=16.dp).background(androidx.compose.ui.graphics.Color.Red))
                            }
                            CompositionLocalProvider(LocalScrolledBackdrop provides content) {
                                Box(Modifier.size(56.dp).cardBackdrop(24.dp).onGloballyPositioned {
                                    samplePoint.set(it.localToScreen(Offset(it.size.width/2f,it.size.height/2f)))
                                })
                            }
                        }
                    }
                } }
                SystemClock.sleep(650)
                val centered=red()
                for(direction in listOf(1f,-1f)) {
                    scenario.onActivity { effect.get().applyToScroll(Offset(0f,2000f*direction),NestedScrollSource.UserInput) { Offset.Zero } }
                    SystemClock.sleep(300)
                    assertTrue("Glass must sample the moved content at the $direction scroll edge",centered>red()+40)
                }
            }
        } finally { wallpaper.recycle() }
    }

    @Test fun glassSamplesHiddenHistoryWithoutDrawingRawTextOutsideThePanel() {
        assumeTrue(Build.VERSION.SDK_INT>=31)
        val ins=InstrumentationRegistry.getInstrumentation()
        val bounds=java.util.concurrent.atomic.AtomicReference(android.graphics.Rect())
        val sourceColor=mutableStateOf(androidx.compose.ui.graphics.Color.Red)
        val maskHeader=mutableStateOf(true)
        fun sample():Pair<Int,Int> {
            val rect=bounds.get()
            val frame=ins.uiAutomation.takeScreenshot()
            return try {
                frame.getPixel(rect.centerX(),rect.centerY()) to frame.getPixel(rect.left/2,rect.centerY())
            } finally { frame.recycle() }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                activity.setContent {
                    CompositionLocalProvider(LocalBlurRadius provides 6f,LocalGlassStyle provides GlassStyle.CLASSIC) {
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                            val content=rememberScrolledBackdrop(true)
                            val edge=remember { app.submarine.ui.ConversationHeaderEdge() }
                            val cardBounds=remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
                            Box(Modifier.matchParentSize().captureScrolledBackdrop(content,
                                header=edge.takeIf { maskHeader.value }) { cardBounds.value.takeUnless { maskHeader.value } }) {
                                Box(Modifier.fillMaxWidth().height(170.dp).background(sourceColor.value)
                                    .onGloballyPositioned {
                                        edge.bottom=it.localToScreen(Offset(0f,it.size.height.toFloat())).y
                                    })
                            }
                            Box(Modifier.align(Alignment.TopCenter).padding(top=70.dp).size(170.dp,56.dp)
                                .graphicsLayer { alpha=if(maskHeader.value) 1f else .5f }
                                .cardBackdrop(RoundedCornerShape(18.dp),content,minimumBlur=8.dp)
                                .onGloballyPositioned {
                                    val p=it.localToScreen(Offset.Zero)
                                    bounds.set(android.graphics.Rect(p.x.toInt(),p.y.toInt(),
                                        p.x.toInt()+it.size.width,p.y.toInt()+it.size.height))
                                    cardBounds.value=androidx.compose.ui.geometry.Rect(p.x,p.y,p.x+it.size.width,p.y+it.size.height)
                                })
                        }
                    }
                }
            }
            SystemClock.sleep(650)
            val (red,outsideRed)=sample()
            scenario.onActivity { sourceColor.value=androidx.compose.ui.graphics.Color.Blue }
            SystemClock.sleep(300)
            val (blue,outsideBlue)=sample()
            assertTrue(Color.red(red)>160 && Color.blue(blue)>160)
            assertTrue(Color.red(outsideRed)<15 && Color.blue(outsideBlue)<15)
            scenario.onActivity { maskHeader.value=false }
            SystemClock.sleep(300)
            val (insideCard,outsideCard)=sample()
            assertTrue("Only the glass should draw over the hidden history",Color.blue(insideCard) in 70..180)
            assertTrue("Messages beside the card remain visible",Color.blue(outsideCard)>230)
        }
    }

    @Test fun joinedMessageShineHasNoSeamsAndCanBeTurnedOff() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val wallpaper=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val outline=mutableStateOf(true)
        val joined=mutableStateOf(true)
        val bounds=java.util.concurrent.atomic.AtomicReference(android.graphics.Rect())
        fun sample():Pair<Int,Int> {
            val rect=bounds.get()
            val frame=ins.uiAutomation.takeScreenshot()
            return try {
                val x=rect.left+rect.width()/8
                val top=(rect.top..rect.top+2).maxOf { Color.red(frame.getPixel(x,it)) }
                val middle=(rect.centerY()-2..rect.centerY()+2).maxOf { Color.red(frame.getPixel(x,it)) }
                top to middle
            } finally { frame.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                    val backdrop=remember { WallpaperBackdrop() }
                    CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides 8f,
                        LocalBlurMessageBubbles provides true,LocalGlassStyle provides GlassStyle.STRONG,LocalGlassOutline provides outline.value) {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=backdrop)
                            val shared=rememberJoinedMessageBackdrop(joined.value)
                            CompositionLocalProvider(LocalJoinedMessageBackdrop provides shared) {
                            Column(Modifier.recordJoinedMessageBackdrop(shared).onGloballyPositioned {
                                val p=it.localToScreen(Offset.Zero)
                                bounds.set(android.graphics.Rect(p.x.toInt(),p.y.toInt(),p.x.toInt()+it.size.width,p.y.toInt()+it.size.height))
                            }) {
                                val shape=RoundedCornerShape(topStart=8.dp,topEnd=8.dp)
                                Box(Modifier.size(176.dp,54.dp).messageBackdrop(shape,joinBelow=joined.value,
                                    joinedBubble=JoinedBubble("run","top").takeIf { joined.value }))
                                Box(Modifier.size(176.dp,54.dp).messageBackdrop(RoundedCornerShape(bottomStart=8.dp),joinAbove=joined.value,
                                    joinedBubble=JoinedBubble("run","bottom").takeIf { joined.value }))
                            }
                            }
                        }
                    }
                } }
                SystemClock.sleep(650)
                val joinedFrame=sample()
                scenario.onActivity { joined.value=false }
                SystemClock.sleep(300)
                val separate=sample()
                scenario.onActivity { outline.value=false }
                SystemClock.sleep(300)
                val disabled=sample()
                assertTrue("Outer edge remains visible",joinedFrame.first>disabled.first+10)
                assertTrue("Joined seam is suppressed",separate.second>joinedFrame.second+10)
                assertTrue("Turning off the outline also hides the seam",separate.second>disabled.second+10)
            }
        } finally { wallpaper.recycle() }
    }

    @Test fun globalVolumeHighlightLightsOneSideAndShadesTheBottomOfACard() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val wallpaper=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val highlight=mutableStateOf(GlassHighlight.ORIGINAL)
        val enabled=mutableStateOf(true)
        val bounds=java.util.concurrent.atomic.AtomicReference(android.graphics.Rect())
        data class Rim(val upperLeft:Int,val upperRight:Int,val left:Int,val right:Int,
            val bottomEdge:Int,val bottomBevel:Int)
        val density=ins.targetContext.resources.displayMetrics.density
        val innerStart=kotlin.math.ceil(density).toInt()
        val innerEnd=kotlin.math.ceil(2.5*density).toInt()
        fun sample():Rim {
            ins.waitForIdleSync()
            val rect=bounds.get()
            val frame=ins.uiAutomation.takeScreenshot()
            return try {
                fun horizontal(x:Int,y:Int)=(-3..3).sumOf { dx -> Color.red(frame.getPixel(x+dx,y)) }/7
                fun vertical(x:Int,y:Int)=(-3..3).sumOf { dy -> Color.red(frame.getPixel(x,y+dy)) }/7
                val inset=rect.width()/10
                val nearTop=rect.top+rect.height()/3
                val lowerRight=rect.right-rect.width()/5
                // The bright outline hugs the outer edge. The lower shadow falls on the inner bevel.
                Rim(
                    upperLeft=horizontal(rect.left+inset,rect.top),
                    upperRight=horizontal(rect.right-inset,rect.top),
                    left=vertical(rect.left,nearTop),
                    right=vertical(rect.right-1,nearTop),
                    bottomEdge=horizontal(lowerRight,rect.bottom-1),
                    bottomBevel=(innerStart..innerEnd).minOf { horizontal(lowerRight,rect.bottom-1-it) }
                )
            } finally { frame.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                        val backdrop=remember { WallpaperBackdrop() }
                        CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides 8f,
                            LocalGlassStyle provides GlassStyle.STRONG,LocalGlassOutline provides enabled.value,
                            LocalGlassHighlight provides highlight.value) {
                            Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                                SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=backdrop)
                                Box(Modifier.size(176.dp,92.dp).cardBackdrop(10.dp).onGloballyPositioned {
                                    val p=it.localToScreen(Offset.Zero)
                                    bounds.set(android.graphics.Rect(p.x.toInt(),p.y.toInt(),p.x.toInt()+it.size.width,p.y.toInt()+it.size.height))
                                })
                            }
                        }
                    }
                }
                SystemClock.sleep(650)
                val original=sample()
                scenario.onActivity { highlight.value=GlassHighlight.VOLUME }
                SystemClock.sleep(300)
                val volume=sample()
                scenario.onActivity { enabled.value=false }
                SystemClock.sleep(300)
                val plain=sample()
                assertTrue("The original highlight brightens the lower-right rim",original.bottomEdge>plain.bottomEdge+3)
                assertTrue("The upper-left highlight is brighter ($volume)",volume.upperLeft>volume.upperRight+10)
                assertTrue("The side edges catch different amounts of light ($volume, $plain)",
                    volume.left>volume.right+10 && volume.right>plain.right)
                assertTrue("The inner lower bevel is shaded ($volume, $plain)",volume.bottomBevel<plain.bottomBevel-10)
            }
        } finally { wallpaper.recycle() }
    }

    @Test fun attachmentLimitDialogSamplesHistoryWithReadableOpacity() {
        assumeTrue(Build.VERSION.SDK_INT>=31)
        val ins=InstrumentationRegistry.getInstrumentation()
        val historyColor=mutableStateOf(androidx.compose.ui.graphics.Color.Black)
        val showDialog=mutableStateOf(false)
        val wallpaper=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        fun center():IntArray {
            ins.waitForIdleSync()
            val screenshot=ins.uiAutomation.takeScreenshot()
            return try {
                IntArray(80*80).also {
                    screenshot.getPixels(it,0,80,screenshot.width/2-40,screenshot.height/2-40,80,80)
                }
            } finally { screenshot.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                        MaterialTheme {
                            val backdrop=remember { WallpaperBackdrop() }
                            CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides 8f) {
                                Box(Modifier.fillMaxSize()) {
                                    SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=backdrop)
                                    val history=rememberScrolledBackdrop()
                                    Box(Modifier.fillMaxSize().captureScrolledBackdrop(history).background(historyColor.value))
                                    ImportFeedback(false,AttachmentTooLarge(android.net.Uri.EMPTY,"fixture.mov").takeIf { showDialog.value },
                                        historyBackdrop=history,onDismiss={},share={})
                                }
                            }
                        }
                    }
                }
                SystemClock.sleep(350)
                scenario.onActivity { showDialog.value=true }
                SystemClock.sleep(550)
                val dark=center()
                scenario.onActivity { showDialog.value=false; historyColor.value=androidx.compose.ui.graphics.Color.White }
                SystemClock.sleep(450)
                scenario.onActivity { showDialog.value=true }
                SystemClock.sleep(550)
                val light=center()
                val middleDelta=dark.indices.map { Color.red(light[it])-Color.red(dark[it]) }.sorted()[dark.size/2]
                assertTrue("The dialog should respond to the history under it while keeping a readable tint ($middleDelta)",
                    middleDelta in 12..75)
            }
        } finally { wallpaper.recycle() }
    }

    @Test fun updatePromptWaitsForStartupAndKeepsFoundRelease() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val ready=mutableStateOf(false)
        val checks=java.util.concurrent.atomic.AtomicInteger()
        val version="0.3.4"
        val title=ins.targetContext.getString(R.string.ui_available_version)+version
        fun hasTitle(node:android.view.accessibility.AccessibilityNodeInfo?):Boolean {
            if(node==null) return false
            return node.text?.toString()==title || (0 until node.childCount).any { hasTitle(node.getChild(it)) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        androidx.compose.material3.Text(if(ready.value) "Contacts" else "Loading")
                        UpdatePrompt(automatic=false,manualRequest=1,presentationReady=ready.value,checkRelease={
                            checks.incrementAndGet()
                            Release(version,1411,"",0,"","")
                        })
                    }
                }
            } }
            repeat(40) { if(checks.get()==0) SystemClock.sleep(50) }
            assertEquals(1,checks.get())
            ins.waitForIdleSync()
            assertFalse("The update should not cover the splash screen",hasTitle(ins.uiAutomation.rootInActiveWindow))
            scenario.onActivity { ready.value=true }
            val shown=(1..40).any {
                if(Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                hasTitle(ins.uiAutomation.rootInActiveWindow).also { if(!it) SystemClock.sleep(50) }
            }
            assertTrue("The update found during startup should be shown over contacts",shown)
            assertEquals(1,checks.get())
        }
    }

    @Test fun updateDialogKeepsBothActionsOpaqueOverGlass() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val primary=androidx.compose.ui.graphics.Color(0xff2456a9)
        val wallpaper=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val busy=mutableStateOf(false)
        val showing=mutableStateOf(true)
        val dark=mutableStateOf(true)
        fun action(label:Int):android.view.accessibility.AccessibilityNodeInfo {
            val text=ins.targetContext.getString(label)
            fun find(node:android.view.accessibility.AccessibilityNodeInfo?):android.view.accessibility.AccessibilityNodeInfo? {
                if(node==null) return null
                if(node.text?.toString()==text) return node
                for(i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
                return null
            }
            repeat(40) {
                ins.uiAutomation.clearCache()
                val node=find(ins.uiAutomation.rootInActiveWindow)
                generateSequence(node) { it.parent }.firstOrNull { it.isClickable }?.let { return it }
                SystemClock.sleep(50)
            }
            error("Missing update dialog action")
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                        val scheme=if(dark.value) androidx.compose.material3.darkColorScheme(primary=primary)
                            else androidx.compose.material3.lightColorScheme(primary=primary)
                        MaterialTheme(colorScheme=scheme) {
                            val backdrop=remember { WallpaperBackdrop() }
                            CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides 10f,
                                LocalGlassStyle provides GlassStyle.STRONG) {
                                val screen=rememberScrolledBackdrop(true)
                                Box(Modifier.fillMaxSize()) {
                                    Box(Modifier.fillMaxSize().captureScrolledBackdrop(screen)) {
                                        SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=backdrop)
                                    }
                                    if(showing.value) UpdateReleaseDialog("0.3.2","",busy.value,.42f,"",
                                        onSkip={showing.value=false},sceneBackdrop=screen,sceneBlur=10f,onUpdate={busy.value=true})
                                }
                            }
                        }
                    }
                }
                for(darkTheme in listOf(true,false)) {
                    scenario.onActivity { dark.value=darkTheme }
                    val buttons=listOf(action(R.string.ui_update),action(R.string.ui_skip))
                    ins.waitForIdleSync()
                    SystemClock.sleep(250)
                    val frame=ins.uiAutomation.takeScreenshot()
                    try {
                        for(button in buttons) {
                            val rect=android.graphics.Rect().also(button::getBoundsInScreen)
                            val pixels=(rect.top until rect.bottom).map { frame.getPixel(rect.left+rect.width()/4,it) }
                            assertTrue("The action should have a solid primary fill",pixels.count { it==0xff2456a9.toInt() }>rect.height()/4)
                        }
                    } finally { frame.recycle() }
                }
                assertTrue(action(R.string.ui_update).performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                ins.waitForIdleSync()
                assertTrue(busy.value)
                scenario.onActivity { busy.value=false }
                assertTrue(action(R.string.ui_skip).performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                ins.waitForIdleSync()
                assertFalse(showing.value)
            }
        } finally { wallpaper.recycle() }
    }

    @Test fun recordingBackdropUsesBlurAndGlassInBothRecordingModes() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val blur=mutableStateOf(0f)
        val style=mutableStateOf(GlassStyle.CLASSIC)
        val held=mutableStateOf(true)
        fun sample():Pair<IntArray,IntArray> {
            val screen=ins.uiAutomation.takeScreenshot()
            return try {
                val y=screen.height/5
                val center=IntArray(screen.width/4) { x -> Color.red(screen.getPixel(screen.width/16+x,y)) }
                // Strong glass bends the scene along the edge. The center only shows smoothing.
                val edge=IntArray(minOf(104,screen.width/4)) { x -> Color.red(screen.getPixel(x,y)) }
                center to edge
            } finally { screen.recycle() }
        }
        fun IntArray.contrast()=maxOrNull()!!-minOrNull()!!
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalBlurRadius provides blur.value,LocalGlassStyle provides style.value) {
                        HeldCircleHost {
                            Canvas(Modifier.fillMaxSize()) {
                                drawRect(androidx.compose.ui.graphics.Color.Black)
                                for(x in 0 until size.width.toInt() step 32) {
                                    if(x/32%2==0) drawRect(androidx.compose.ui.graphics.Color.White,
                                        Offset(x.toFloat(),0f),Size(32f,size.height))
                                }
                            }
                            VideoCircleRecording(VideoPortholeStyle.entries.first(),VideoCircleControls(),emptyList(),held.value,
                                remaining=60,recording=true,shown=true,flying=false,review=null,onTexture={},onTextureLost={},
                                toggleCamera={},toggleLight={},cancel={},finish={},holdControl=null)
                        }
                    }
                }
            } }
            val failures=mutableListOf<String>()
            for(useHold in listOf(true,false)) {
                scenario.onActivity { held.value=useHold; blur.value=0f; style.value=GlassStyle.CLASSIC }
                SystemClock.sleep(650)
                val (plain,_)=sample()
                scenario.onActivity { blur.value=12f }
                SystemClock.sleep(500)
                val (blurred,blurredEdge)=sample()
                scenario.onActivity { style.value=GlassStyle.STRONG }
                SystemClock.sleep(500)
                val (_,glassEdge)=sample()
                if(plain.contrast()<=30) failures+="Stripes too dark in hold=$useHold"
                if(blurred.contrast()>=plain.contrast()*.65) {
                    failures+="Insufficient blur in hold=$useHold (${plain.contrast()} → ${blurred.contrast()})"
                }
                val changed=glassEdge.indices.count { kotlin.math.abs(glassEdge[it]-blurredEdge[it])>6 }
                if(changed<=glassEdge.size/10) failures+="Glass edge in hold=$useHold ($changed/${glassEdge.size} samples)"
            }
            assertTrue(failures.joinToString("\n"),failures.isEmpty())
        }
    }

    @Test fun allThreeGlassLevelsRenderDifferentlyOverWallpaper() = glassLevelsRenderDifferently(joined=false)

    @Test fun joinedMessageGlassLevelsRenderDifferentlyOverWallpaper() = glassLevelsRenderDifferently(joined=true)

    private fun glassLevelsRenderDifferently(joined:Boolean) {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val size=256
        val pixels=IntArray(size*size) { index ->
            if((index%size/5+index/size/5)%2==0) Color.WHITE else Color.BLUE
        }
        val bitmap=Bitmap.createBitmap(pixels,size,size,Bitmap.Config.ARGB_8888)
        val style=mutableStateOf(GlassStyle.CLASSIC)
        fun frame():IntArray {
            val screenshot=ins.uiAutomation.takeScreenshot()
            return try {
                IntArray(240*200).also {
                    screenshot.getPixels(it,0,240,screenshot.width/2-120,screenshot.height/2-100,240,200)
                }
            } finally { screenshot.recycle() }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                    MaterialTheme {
                        val backdrop=remember { WallpaperBackdrop() }
                        CompositionLocalProvider(
                            LocalBlurRadius provides 8f,LocalCardBackdrop provides backdrop,LocalGlassStyle provides style.value,
                            LocalBlurMessageBubbles provides true,LocalGlassOutline provides false
                        ) {
                            Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                                SceneWallpaper(LoadedWallpaper(bitmap),brightness=1f,regions=backdrop)
                                if(joined) {
                                    val shared=rememberJoinedMessageBackdrop(true)
                                    CompositionLocalProvider(LocalJoinedMessageBackdrop provides shared) {
                                        Column(Modifier.recordJoinedMessageBackdrop(shared)) {
                                            Box(Modifier.size(200.dp,38.dp).messageBackdrop(
                                                RoundedCornerShape(topStart=22.dp,topEnd=22.dp),joinBelow=true,
                                                joinedBubble=JoinedBubble("run","first")))
                                            Box(Modifier.size(200.dp,38.dp).messageBackdrop(
                                                RoundedCornerShape(bottomStart=22.dp,bottomEnd=22.dp),joinAbove=true,
                                                joinedBubble=JoinedBubble("run","second")))
                                        }
                                    }
                                } else Box(Modifier.size(200.dp,76.dp).cardBackdrop(RoundedCornerShape(22.dp)))
                            }
                        }
                    }
                } }
                SystemClock.sleep(450)
                var previous=frame()
                for(level in listOf(GlassStyle.SOFT,GlassStyle.MEDIUM,GlassStyle.STRONG)) {
                    scenario.onActivity { style.value=level }
                    SystemClock.sleep(350)
                    val current=frame()
                    val changed=current.indices.count {
                        kotlin.math.abs(Color.red(current[it])-Color.red(previous[it]))>8
                    }
                    assertTrue("The $level level must visibly change the sampled wallpaper ($changed pixels)",changed>120)
                    previous=current
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun volumeReflectsTheSceneAndKeepsASoftBevelOnDarkWallpaper() =
        volumeReflectsTheScene(GlassStyle.STRONG)

    @Test fun extraVolumeReflectsTheSceneAndKeepsASoftBevelOnDarkWallpaper() =
        volumeReflectsTheScene(GlassStyle.EXTRA)

    private fun volumeReflectsTheScene(style:GlassStyle) {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val uniform=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(53,56,59)) }
        val pixels=IntArray(256*256) { index ->
            if((index%256/7+index/256/6)%2==0) Color.WHITE else Color.BLUE
        }
        val pattern=Bitmap.createBitmap(pixels,256,256,Bitmap.Config.ARGB_8888)
        val patterned=mutableStateOf(true)
        val outline=mutableStateOf(false)
        val tintOpacity=mutableStateOf(.70f)
        val bounds=java.util.concurrent.atomic.AtomicReference<android.graphics.Rect>()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent {
                        val backdrop=remember { WallpaperBackdrop() }
                        CompositionLocalProvider(
                            LocalBlurRadius provides 8f,LocalCardBackdrop provides backdrop,
                            LocalGlassStyle provides style,LocalGlassOutline provides outline.value,
                            LocalGlassHighlight provides GlassHighlight.VOLUME
                        ) {
                            Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                                SceneWallpaper(LoadedWallpaper(if(patterned.value) pattern else uniform),brightness=1f,regions=backdrop)
                                Box(Modifier.size(200.dp,76.dp).onGloballyPositioned {
                                    val origin=it.localToScreen(Offset.Zero)
                                    bounds.set(android.graphics.Rect(origin.x.toInt(),origin.y.toInt(),
                                        origin.x.toInt()+it.size.width,origin.y.toInt()+it.size.height))
                                }.cardBackdrop(RoundedCornerShape(22.dp),
                                    panelTint=androidx.compose.ui.graphics.Color(0xFF172832).copy(alpha=tintOpacity.value)))
                            }
                        }
                    }
                }
                fun band(depth:Int=1):IntArray {
                    val rect=checkNotNull(bounds.get())
                    val screenshot=ins.uiAutomation.takeScreenshot()
                    return try {
                        IntArray(360) { index ->
                            val x=rect.left+(rect.width()*(.10f+index%60*.80f/60)).toInt()
                            val y=rect.top+(rect.height()*(depth+index/60)/76f).toInt()
                            Color.red(screenshot.getPixel(x,y))
                        }
                    } finally { screenshot.recycle() }
                }
                fun changed(first:IntArray,second:IntArray):Int =
                    first.indices.count { kotlin.math.abs(first[it]-second[it])>4 }
                SystemClock.sleep(550)
                val plain=band()
                scenario.onActivity { outline.value=true }
                SystemClock.sleep(350)
                assertTrue("The bevel should reflect details through the panel tint",changed(plain,band())>20)
                scenario.onActivity { patterned.value=false }
                SystemClock.sleep(650)
                val darkEdge=band()
                if(style==GlassStyle.EXTRA) {
                    assertTrue("The glossy contour stays distinct through the tint",darkEdge.average()>band(7).average()+4.0)
                }
                val darkCenter=band(32)
                if(style==GlassStyle.EXTRA) {
                    scenario.onActivity { tintOpacity.value=1f }
                    SystemClock.sleep(350)
                    assertTrue("The contour stays visible over a fully opaque panel",band().average()>band(7).average()+4.0)
                    assertTrue("Opacity changes the panel fill",kotlin.math.abs(darkCenter.average()-band(32).average())>4.0)
                    scenario.onActivity { tintOpacity.value=.70f }
                }
                scenario.onActivity { outline.value=false }
                SystemClock.sleep(350)
                assertTrue("The glass bevel should stay visible on a dark wallpaper",changed(darkEdge,band())>20)
                assertTrue("The highlight should fade before the center",changed(darkCenter,band(32))<8)
            }
        } finally { uniform.recycle(); pattern.recycle() }
    }
}
