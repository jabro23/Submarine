package app.submarine

import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import app.submarine.core.GlassStyle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SettingsFeedbackLayoutTest {
    @Test fun callNoticeSamplesTheCallContentInsteadOfTheChatWallpaper() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val wallpaper=android.graphics.Bitmap.createBitmap(64,64,android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(android.graphics.Color.MAGENTA) }
        val callColor=mutableStateOf(Color(0xff303030))
        val ready=CountDownLatch(1)
        lateinit var report:(String,Boolean)->Unit
        val label=ins.targetContext.getString(R.string.vk_turn_ready)
        fun find(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.text?.toString()==label && node.isVisibleToUser) return node
            for(i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    val backdrop=remember { WallpaperBackdrop() }
                    MaterialTheme {
                        CompositionLocalProvider(LocalCardBackdrop provides backdrop,
                            LocalBlurRadius provides 10f,LocalGlassStyle provides GlassStyle.MEDIUM) {
                            Box(Modifier.fillMaxSize()) {
                                SceneWallpaper(LoadedWallpaper(wallpaper),brightness=1f,regions=backdrop)
                                CallFeedbackHost {
                                    val inheritedWallpaper=LocalCardBackdrop.current
                                    val inheritedScroll=LocalScrolledBackdrop.current
                                    report=LocalSettingsFeedback.current
                                    SideEffect {
                                        assertNull("A call cannot inherit a chat wallpaper",inheritedWallpaper)
                                        assertNull("A call cannot inherit chat scroll content",inheritedScroll)
                                        ready.countDown()
                                    }
                                    Box(Modifier.fillMaxSize().background(callColor.value))
                                }
                            }
                        }
                    }
                } }
                assertTrue("Call feedback host is composed",ready.await(5,TimeUnit.SECONDS))
                scenario.onActivity { report(label,true) }
                val deadline=SystemClock.elapsedRealtime()+5_000
                var bounds:Rect?=null
                while(bounds==null && SystemClock.elapsedRealtime()<deadline) {
                    if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                    bounds=find(ins.uiAutomation.rootInActiveWindow)?.let { Rect().also(it::getBoundsInScreen) }
                    if(bounds==null) SystemClock.sleep(60)
                }
                checkNotNull(bounds) { "Call feedback notice not visible" }
                SystemClock.sleep(300)
                if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                val textBounds=Rect().also(checkNotNull(find(ins.uiAutomation.rootInActiveWindow))::getBoundsInScreen)
                val aboveText=(5*ins.targetContext.resources.displayMetrics.density).toInt()
                fun pixel():Int {
                    val screen=checkNotNull(ins.uiAutomation.takeScreenshot())
                    return try { screen.getPixel(textBounds.centerX(),textBounds.top-aboveText) }
                    finally { screen.recycle() }
                }
                val dark=pixel()
                assertNotEquals("The sample must be inside the tinted notice",android.graphics.Color.rgb(48,48,48),dark)
                scenario.onActivity { callColor.value=Color(0xffd0d0d0) }
                SystemClock.sleep(250)
                val light=pixel()
                val redDifference=android.graphics.Color.red(light)-android.graphics.Color.red(dark)
                assertTrue("The background of the notice must follow the actual call content: $redDifference",redDifference>12)
            }
        } finally { wallpaper.recycle() }
    }

    @Test fun approachingSignInRequiresTappingTheNoticeAction() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val ready=CountDownLatch(1)
        val opened=CountDownLatch(1)
        lateinit var report:(String,String,()->Unit)->Unit
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme { SettingsFeedbackHost {
                report=LocalSettingsActionFeedback.current
                SideEffect { ready.countDown() }
                Text("Profile")
            } } } }
            assertTrue("Feedback host composed",ready.await(5,TimeUnit.SECONDS))
            scenario.onActivity { report("Sign-in required","Open sign-in") { opened.countDown() } }
            assertEquals(1L,opened.count)
            fun find(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
                if(node==null) return null
                if(node.text?.toString()?.contains("Open sign-in")==true) return node
                for(i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
                return null
            }
            val label=(1..30).firstNotNullOfOrNull {
                Thread.sleep(100)
                find(ins.uiAutomation.rootInActiveWindow)
            } ?: error("Sign-in action not visible")
            val button=if(label.isClickable) label else label.parent
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertTrue(opened.await(2,TimeUnit.SECONDS))
        }
    }

    @Test fun overlayDoesNotMoveForm() {
        val ins=InstrumentationRegistry.getInstrumentation()
        var y=-1f
        lateinit var report:(String,Boolean)->Unit
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme { SettingsFeedbackHost {
                report=LocalSettingsFeedback.current
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    Text("Профиль"); Spacer(Modifier.height(120.dp))
                    Text("Поле профиля",Modifier.onGloballyPositioned { y=it.positionInWindow().y })
                }
            } } } }
            ins.waitForIdleSync();Thread.sleep(350)
            val initial=y
            assertTrue(initial>0)
            scenario.onActivity {report("Профиль сохранён",true)}
            for(wait in listOf(120L,300L,4200L)) {
                Thread.sleep(wait); ins.waitForIdleSync()
                assertEquals(initial,y,0f)
            }
        }
    }
}
