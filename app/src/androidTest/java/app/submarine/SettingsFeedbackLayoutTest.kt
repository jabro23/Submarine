package app.submarine

import android.view.accessibility.AccessibilityNodeInfo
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
