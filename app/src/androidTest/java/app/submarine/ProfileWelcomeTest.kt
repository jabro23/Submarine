package app.submarine

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.ProfileWelcome
import app.submarine.ui.SubmarineTheme
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProfileWelcomeTest {
    @Test fun firstLaunchActions() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val automation=instrumentation.uiAutomation
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.text?.toString()==label) return node
            for(i in 0 until node.childCount) find(node.getChild(i),label)?.let {return it}
            return null
        }
        fun button(label:String):AccessibilityNodeInfo {
            repeat(30) {
                if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                find(automation.rootInActiveWindow,label)?.let { return it }
                SystemClock.sleep(100)
            }
            error(label)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val repo=(activity.application as SubmarineApp).repository
                activity.setContent { SubmarineTheme(dark=true) { ProfileWelcome(repo) {} } }
            }
            assertNotNull(button("Импортировать профиль"))
            val create=button("Создать профиль")
            val screenshot=automation.takeScreenshot()
            try {
                File(instrumentation.targetContext.cacheDir,"welcome-preview.png").outputStream().use {
                    assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG,100,it))
                }
            } finally {screenshot.recycle()}
            assertTrue(generateSequence(create){it.parent}.first {it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertNotNull(button("Ваш профиль"))
            SystemClock.sleep(350)
            val back=button("Назад")
            assertTrue(generateSequence(back){it.parent}.first {it.isClickable}.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertNotNull(button("Создать профиль"))
        }
    }
}
