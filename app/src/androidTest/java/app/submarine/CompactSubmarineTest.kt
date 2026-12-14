package app.submarine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect as ScreenRect
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.ConnectionBezelRange
import app.submarine.net.ConnectionUptime
import app.submarine.net.ServiceAccess
import app.submarine.ui.BezelOverflowOverlay
import app.submarine.ui.BezelBubbleStream
import app.submarine.ui.FrostedAlertDialog
import app.submarine.ui.ConnectionSubmarine
import app.submarine.ui.bezelOverflow
import app.submarine.ui.drawDetailedSubmarine
import app.submarine.ui.drawBezelOverflow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class CompactSubmarineTest {
    @Test fun startupSubmarineStaysRoundOnANarrowPortraitScreen() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val automation=instrumentation.uiAutomation
        val description="Субмарина на поверхности, свет выключен"
        fun findSubmarine(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null || node.contentDescription?.toString()==description) return node
            for(index in 0 until node.childCount) findSubmarine(node.getChild(index))?.let { return it }
            return null
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    Box(Modifier.size(280.dp,560.dp)) {
                        DiveScreen(rounded=true,showEntryBackdrop=false) {}
                    }
                }
            } }
            val deadline=SystemClock.uptimeMillis()+5_000
            val bounds=ScreenRect()
            while(bounds.isEmpty && SystemClock.uptimeMillis()<deadline) {
                if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                findSubmarine(automation.rootInActiveWindow)?.getBoundsInScreen(bounds)
                if(bounds.isEmpty) SystemClock.sleep(50)
            }
            assertFalse("The startup submarine is visible",bounds.isEmpty)
            assertEquals("The startup porthole stays square",bounds.width(),bounds.height())
        }
    }

    @Test fun fullSizeBezelCoversTheOutsideOfThePorthole() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val area=AtomicReference<Rect>()
        val uptime=ConnectionUptime(SystemClock.elapsedRealtime()-60_000L)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme(surfaceContainerHighest=Color.Green)) {
                    Box(Modifier.fillMaxSize(),contentAlignment=androidx.compose.ui.Alignment.Center) {
                        ConnectionSubmarine(ServiceAccess.GOOGLE,Modifier.size(200.dp).onGloballyPositioned {
                            area.set(Rect(it.positionOnScreen(),Size(it.size.width.toFloat(),it.size.height.toFloat())))
                        },bezelUptime=uptime,relief=true)
                    }
                }
            } }
            instrumentation.waitForIdleSync()
            Thread.sleep(520)
            val bounds=checkNotNull(area.get())
            val bitmap=instrumentation.uiAutomation.takeScreenshot()
            try {
                val color=bitmap.getPixel(bounds.center.x.toInt(),bounds.bottom.toInt()-2)
                assertTrue("The bezel track should reach the bottom edge",
                    android.graphics.Color.green(color)>180 && android.graphics.Color.blue(color)<90)
            } finally { bitmap.recycle() }
        }
    }

    @Test fun portholeReliefShadesTheInnerBezelWithoutCoveringItsOuterEdge() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val flat=AtomicReference<Rect>()
        val raised=AtomicReference<Rect>()
        val uptime=ConnectionUptime(SystemClock.elapsedRealtime()-60_000L)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    Row(Modifier.padding(start=16.dp,top=88.dp),horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                        listOf(false to flat,true to raised).forEach { (relief,bounds) ->
                            ConnectionSubmarine(ServiceAccess.GOOGLE,Modifier.size(112.dp).onGloballyPositioned {
                                bounds.set(Rect(it.positionOnScreen(),Size(it.size.width.toFloat(),it.size.height.toFloat())))
                            },compact=true,animateCompact=false,bezelUptime=uptime,relief=relief)
                        }
                    }
                }
            } }
            fun brightness(bitmap:Bitmap,area:Rect,position:Float):Int = (-2..2).sumOf { dx ->
                val color=bitmap.getPixel(area.center.x.toInt()+dx,(area.top+area.height*position).toInt())
                android.graphics.Color.red(color)+android.graphics.Color.green(color)+android.graphics.Color.blue(color)
            }
            instrumentation.waitForIdleSync()
            Thread.sleep(520)
            val bitmap=instrumentation.uiAutomation.takeScreenshot()
            try {
                val flatArea=checkNotNull(flat.get())
                val raisedArea=checkNotNull(raised.get())
                fun difference(position:Float)=brightness(bitmap,flatArea,position)-brightness(bitmap,raisedArea,position)
                val shadow=(909..953).maxOf { difference(it/1000f) }
                assertTrue("The lower bevel should darken, observed brightness change $shadow",shadow>30)
                assertEquals("The outer bezel stays visible",0,difference(.985f))
            } finally { bitmap.recycle() }
        }
    }

    @Test fun invisiblePortholeLetsExistingBubblesFinishAndResumesAtItsNewPosition() {
        val stream=BezelBubbleStream()
        val first=Rect(264f,140f,336f,212f)
        val returned=first.translate(Offset(0f,20f))
        stream.advance(0L,first)
        stream.advance(140L,first)
        val launched=stream.particles
        stream.advance(300L,null)
        assertEquals(launched,stream.particles)
        assertTrue(stream.particles.all { it.age(stream.time)>0f })
        stream.advance(400L,returned)
        assertTrue(stream.particles.size>launched.size)
        assertEquals(launched,stream.particles.take(launched.size))
        assertTrue(stream.particles.drop(launched.size).all { it.anchor==returned })
        stream.advance(4_000L,null)
        assertTrue(stream.particles.isEmpty())
        val compact=BezelBubbleStream()
        compact.advance(0L,first,1.5f)
        assertTrue(compact.particles.first().age(600L)>launched.first().age(600L))
    }

    @Test fun compactPortholeAddsSeveralShoalsAndCancelsUnbornBubblesWhenHidden() {
        val anchor=Rect(264f,140f,336f,212f)
        val stream=BezelBubbleStream(extraShoals=true)
        for(time in 0L..300L step 30L) stream.advance(time,anchor,1.5f)
        val particles=stream.particles
        val shoals=particles.filter { it.shoalLane!=null }
        assertTrue(shoals.size>=10)
        assertTrue(shoals.maxOf { it.shoalLane!! }-shoals.minOf { it.shoalLane!! }>.35f)
        assertTrue(shoals.any { it.born>301 })
        stream.advance(301,null,1.5f)
        assertEquals(particles.filter { it.born<=301 },stream.particles)
        stream.advance(4_000,null,1.5f)
        assertTrue(stream.particles.isEmpty())
    }

    @Test fun networkDialogShowsBubblesAboveItsPortholeUntilReset() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val anchorOnScreen=AtomicReference<Rect>()
        val now=SystemClock.elapsedRealtime()
        val reset=mutableStateOf<Long?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    var anchor by remember { mutableStateOf<Rect?>(null) }
                    FrostedAlertDialog(
                        onDismissRequest={},
                        modifier=Modifier.bezelOverflow(anchor,ConnectionUptime(now-15*60_000L),
                            reset.value,ConnectionBezelRange.MINUTES_15),
                        containerColor=Color.Black,minimumContainerOpacity=1f,useWindowFrost=false,
                        title={Box(Modifier.size(36.dp))},
                        text={Box(Modifier.size(132.dp).onGloballyPositioned {
                            val extent=Size(it.size.width.toFloat(),it.size.height.toFloat())
                            anchor=Rect(it.positionInRoot(),extent)
                            anchorOnScreen.set(Rect(it.positionOnScreen(),extent))
                        })},
                        confirmButton={}
                    )
                }
            } }
            fun bubblesAbove():Int {
                val anchor=anchorOnScreen.get() ?: return 0
                val screenshot=instrumentation.uiAutomation.takeScreenshot()
                try {
                    val left=anchor.left.toInt()
                    val width=anchor.width.toInt()
                    val bottom=anchor.top.toInt()
                    val height=minOf((anchor.height/3).toInt(),bottom)
                    val pixels=IntArray(width*height)
                    screenshot.getPixels(pixels,0,width,left,bottom-height,width,height)
                    return pixels.count { color ->
                        android.graphics.Color.blue(color)>120 && android.graphics.Color.green(color)>100 &&
                            android.graphics.Color.blue(color)>android.graphics.Color.red(color)+18
                    }
                } finally { screenshot.recycle() }
            }
            fun waitFor(result:()->Boolean):Boolean {
                repeat(15) {
                    Thread.sleep(100)
                    if(result()) return true
                }
                return false
            }
            assertTrue("The dialog draws bubbles above its porthole",waitFor { bubblesAbove()>100 })
            scenario.onActivity { reset.value=SystemClock.elapsedRealtime() }
            assertTrue("Reset clears the dialog bubbles",waitFor { bubblesAbove()<40 })
        }
    }

    @Test fun fullBezelShowsOverflowOnTheScreenAndResetClearsIt() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val anchorInWindow=AtomicReference<Rect>()
        val now=SystemClock.elapsedRealtime()
        val uptime=mutableStateOf(ConnectionUptime(now))
        val reset=mutableStateOf<Long?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    var anchor by remember { mutableStateOf<Rect?>(null) }
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        Box(Modifier.offset(x=192.dp,y=142.dp).size(72.dp).onGloballyPositioned { coordinates ->
                            val extent=Size(coordinates.size.width.toFloat(),coordinates.size.height.toFloat())
                            anchor=Rect(coordinates.positionInRoot(),extent)
                            anchorInWindow.set(Rect(coordinates.positionInWindow(),extent))
                        })
                        BezelOverflowOverlay(anchor,uptime.value,reset.value,ConnectionBezelRange.MINUTES_15,
                            Modifier.matchParentSize(),riseSpeed=1.5f,extraShoals=true)
                    }
                }
            } }
            fun bubblesAbove():Int {
                val anchor=anchorInWindow.get() ?: return 0
                val screenshot=instrumentation.uiAutomation.takeScreenshot()
                try {
                    val width=screenshot.width
                    val rows=anchor.top.toInt().coerceIn(0,screenshot.height)
                    val pixels=IntArray(width*rows)
                    screenshot.getPixels(pixels,0,width,0,0,width,rows)
                    return pixels.indices.count { index ->
                        val color=pixels[index]
                        index/width>rows/3 && android.graphics.Color.blue(color)>120 &&
                            android.graphics.Color.green(color)>100 &&
                            android.graphics.Color.blue(color)>android.graphics.Color.red(color)+18
                    }
                } finally { screenshot.recycle() }
            }
            fun waitFor(result:()->Boolean):Boolean {
                repeat(12) {
                    Thread.sleep(100)
                    if(result()) return true
                }
                return false
            }
            assertTrue(waitFor { anchorInWindow.get()!=null })
            assertTrue(bubblesAbove()<100)
            scenario.onActivity { uptime.value=ConnectionUptime(now-15*60_000L) }
            assertTrue("A completed scale must draw outside the porthole",waitFor { bubblesAbove()>180 })
            scenario.onActivity { reset.value=SystemClock.elapsedRealtime() }
            assertTrue("Reset should remove the screen overflow",waitFor { bubblesAbove()<100 })
        }
    }

    @Test fun overflowRendersManyMovingBubblesAboveThePorthole() {
        val width=360
        val height=480
        val anchor=Rect(264f,140f,336f,212f)
        fun frame(phase:Float,opacity:Float):IntArray {
            val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f),LayoutDirection.Ltr,Canvas(bitmap.asImageBitmap()),
                Size(width.toFloat(),height.toFloat())) {
                drawBezelOverflow(anchor,phase,opacity)
            }
            return IntArray(width*height).also {
                bitmap.getPixels(it,0,width,0,0,width,height)
                bitmap.recycle()
            }
        }
        val visible=frame(.24f,1f)
        val above=visible.indices.count { it/width<anchor.top && android.graphics.Color.alpha(visible[it])>110 }
        val faded=frame(.24f,.2f)
        assertTrue("Many small bubbles should be visible above the icon",above>350)
        assertTrue("Both outer quarters of the bezel should emit bubbles",
            visible.indices.any { it%width in anchor.left.toInt()..(anchor.left+18).toInt() && it/width<anchor.top && visible[it]!=0 } &&
            visible.indices.any { it%width in (anchor.right-18).toInt()..anchor.right.toInt() && it/width<anchor.top && visible[it]!=0 })
        assertTrue("Vertical streams stay in their lanes",
            visible.indices.none { (it%width<anchor.left-6 || it%width>anchor.right+6) && visible[it]!=0 })
        assertTrue(visible.indices.none { it/width>anchor.bottom && visible[it]!=0 })
        assertTrue(faded.indices.all { android.graphics.Color.alpha(faded[it])<=android.graphics.Color.alpha(visible[it]) })
        assertFalse(visible.contentEquals(frame(.48f,1f)))
        assertTrue(frame(.24f,0f).all { it==0 })
    }

    @Test fun launcherAndNotificationUseTheSameIconChoice() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val intent=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val original=LauncherIcons.usesPixel(context)
        try {
            for(pixel in listOf(true,false)) {
                LauncherIcons.setPixel(context,pixel)
                val activity=context.packageManager.resolveActivity(intent,0)?.activityInfo
                assertEquals(if(pixel) "app.submarine.LauncherPixel" else "app.submarine.LauncherRounded",activity?.name)
                assertEquals(if(pixel) R.drawable.ic_notification_submarine_pixel else R.drawable.ic_notification_submarine,
                    LauncherIcons.notificationIcon(context))
            }
        } finally {
            LauncherIcons.setPixel(context,original)
        }
    }

    @Test fun underwaterMotionChangesBetweenFramesAndLoopsWithoutAJump() {
        val resources=InstrumentationRegistry.getInstrumentation().targetContext.resources
        val far=BitmapFactory.decodeResource(resources,R.drawable.submarine_kelp_far).asImageBitmap()
        val near=BitmapFactory.decodeResource(resources,R.drawable.submarine_kelp_near).asImageBitmap()
        val size=180
        fun frame(phase:Float,rounded:Boolean):IntArray {
            val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f),LayoutDirection.Ltr,Canvas(bitmap.asImageBitmap()),
                Size(size.toFloat(),size.toFloat())) {
                drawDetailedSubmarine(phase,1f,1f,far,near,compact=true,rounded=rounded)
            }
            return IntArray(size*size).also {
                bitmap.getPixels(it,0,size,0,0,size,size)
                bitmap.recycle()
            }
        }
        for(rounded in listOf(false,true)) {
            assertArrayEquals(frame(0f,rounded),frame(1f,rounded))
            assertFalse(frame(.020f,rounded).contentEquals(frame(.021f,rounded)))
        }
        assertFalse(frame(.020f,false).contentEquals(frame(.020f,true)))
    }
}
