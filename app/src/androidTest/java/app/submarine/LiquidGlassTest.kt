package app.submarine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.GlassStyle
import app.submarine.core.Attachment
import app.submarine.core.VIDEO_CIRCLE_MIME
import app.submarine.core.newId
import app.submarine.core.VideoPortholeStyle
import app.submarine.ui.HeldCircleHost
import app.submarine.ui.LoadedWallpaper
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.LocalCardBackdrop
import app.submarine.ui.LocalGlassStyle
import app.submarine.ui.LocalGlassOutline
import app.submarine.ui.LocalBlurMessageBubbles
import app.submarine.ui.LocalScrolledBackdrop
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
import app.submarine.ui.rememberBackdropOverscroll
import app.submarine.ui.rememberCircleAutoplay
import app.submarine.ui.rememberScrolledBackdrop
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File

class LiquidGlassTest {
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

    @Test fun cachedCircleFramesStopAdvancingDuringScroll() {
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
        val point=java.util.concurrent.atomic.AtomicReference(Offset.Zero)
        val samples=listOf(Color.RED,Color.BLUE).map { color ->
            Bitmap.createBitmap(160,160,Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        }
        val frames=List(48) { samples[it/24] }
        fun sample():Int {
            val screen=ins.uiAutomation.takeScreenshot()
            val p=point.get()
            return try { screen.getPixel(p.x.toInt(),p.y.toInt()) } finally { screen.recycle() }
        }
        try {
            runBlocking { repo.load(); repo.attachmentCache.loadCircleFrames(hash) { frames } }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        CompositionLocalProvider(app.submarine.ui.LocalPauseAttachmentAnimations provides recording.value) {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            VideoCircleThumbnail(repo,repo.identity.id,file,Modifier.onGloballyPositioned {
                                point.set(it.localToScreen(Offset(it.size.width/2f,it.size.height/2f)))
                            },visible=visible.value,onLongPress=null,open={},messageId=null,bubbleVisits=null,scrolling=scrolling.value)
                        }
                        }
                    }
                } }
                SystemClock.sleep(450)
                assertTrue(Color.red(sample())>220)
                scenario.onActivity { scrolling.value=true }
                SystemClock.sleep(950)
                assertTrue(Color.red(sample())>220)
                scenario.onActivity { scrolling.value=false; recording.value=true }
                SystemClock.sleep(950)
                assertTrue(Color.red(sample())>220)
                scenario.onActivity { recording.value=false }
                SystemClock.sleep(2400)
                assertTrue(Color.blue(sample())>220)
                SystemClock.sleep(650)
                assertTrue(Color.blue(sample())>220)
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
                scenario.onActivity { activity -> activity.setContent {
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
                scenario.onActivity { activity -> activity.setContent {
                    val backdrop=remember { WallpaperBackdrop() }
                    CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides 8f,
                        LocalBlurMessageBubbles provides true,LocalGlassStyle provides GlassStyle.STRONG,LocalGlassOutline provides outline.value) {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=backdrop)
                            Column(Modifier.onGloballyPositioned {
                                val p=it.localToScreen(Offset.Zero)
                                bounds.set(android.graphics.Rect(p.x.toInt(),p.y.toInt(),p.x.toInt()+it.size.width,p.y.toInt()+it.size.height))
                            }) {
                                val shape=RoundedCornerShape(topStart=8.dp,topEnd=8.dp)
                                Box(Modifier.size(176.dp,54.dp).messageBackdrop(shape,joinBelow=joined.value))
                                Box(Modifier.size(176.dp,54.dp).messageBackdrop(RoundedCornerShape(bottomStart=8.dp),joinAbove=joined.value))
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

    @Test fun recordingBackdropUsesBlurAndGlassInBothRecordingModes() {
        assumeTrue(Build.VERSION.SDK_INT>=33)
        val ins=InstrumentationRegistry.getInstrumentation()
        val blur=mutableStateOf(0f)
        val style=mutableStateOf(GlassStyle.CLASSIC)
        val held=mutableStateOf(true)
        fun sample():IntArray {
            val screen=ins.uiAutomation.takeScreenshot()
            return try {
                IntArray(screen.width/4) { x -> Color.red(screen.getPixel(screen.width/16+x,screen.height/5)) }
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
                                for(x in 0 until size.width.toInt() step 8) {
                                    if(x/8%2==0) drawRect(androidx.compose.ui.graphics.Color.White,
                                        Offset(x.toFloat(),0f),Size(8f,size.height))
                                }
                            }
                            VideoCircleRecording(VideoPortholeStyle.entries.first(),VideoCircleControls(),emptyList(),held.value,
                                remaining=60,recording=true,shown=true,flying=false,review=null,onTexture={},onTextureLost={},
                                toggleCamera={},toggleLight={},cancel={},finish={},holdControl=null)
                        }
                    }
                }
            } }
            for(useHold in listOf(true,false)) {
                scenario.onActivity { held.value=useHold; blur.value=0f; style.value=GlassStyle.CLASSIC }
                SystemClock.sleep(650)
                val plain=sample()
                scenario.onActivity { blur.value=12f }
                SystemClock.sleep(500)
                val blurred=sample()
                scenario.onActivity { style.value=GlassStyle.STRONG }
                SystemClock.sleep(500)
                val glass=sample()
                assertTrue("The dark scrim must leave the stripes visible in hold=$useHold",plain.contrast()>30)
                assertTrue("Classic blur must smooth the stripes in hold=$useHold (${plain.contrast()} → ${blurred.contrast()})",
                    blurred.contrast()<plain.contrast()*.65)
                assertTrue("Glass must render a different background in hold=$useHold",
                    glass.indices.count { kotlin.math.abs(glass[it]-blurred[it])>6 }>glass.size/10)
            }
        }
    }

    @Test fun allThreeGlassLevelsRenderDifferentlyOverWallpaper() {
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
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        val backdrop=remember { WallpaperBackdrop() }
                        CompositionLocalProvider(
                            LocalBlurRadius provides 8f,LocalCardBackdrop provides backdrop,LocalGlassStyle provides style.value
                        ) {
                            Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                                SceneWallpaper(LoadedWallpaper(bitmap),brightness=1f,regions=backdrop)
                                Box(Modifier.size(200.dp,76.dp).cardBackdrop(RoundedCornerShape(22.dp)))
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
}
