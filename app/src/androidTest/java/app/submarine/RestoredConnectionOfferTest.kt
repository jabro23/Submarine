package app.submarine

import android.content.res.Configuration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.RestoredConnectionOffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoredConnectionOfferTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun usesBothLocalizations() {
        val context = instrumentation.targetContext
        fun title(locale: Locale): String {
            val configuration = Configuration(context.resources.configuration).apply { setLocale(locale) }
            return context.createConfigurationContext(configuration).getString(R.string.ui_profile_restored)
        }
        assertEquals("Profile restored", title(Locale.ENGLISH))
        assertEquals("Профиль восстановлен", title(Locale.forLanguageTag("ru")))
    }

    @Test fun quickSetupAndLaterBothCloseTheOffer() {
        for (open in listOf(true, false)) {
            val visible = mutableStateOf(true)
            val selected = AtomicReference<Boolean>()
            val closed = CountDownLatch(1)
            val action = if (open) R.string.ui_open_quick_setup else R.string.ui_later
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var label: String
                scenario.onActivity { activity ->
                    label = activity.getString(action)
                    activity.setContent {
                        MaterialTheme {
                            if (visible.value) RestoredConnectionOffer {
                                selected.set(it)
                                visible.value = false
                                closed.countDown()
                            }
                        }
                    }
                }
                val button = waitForButton(label)
                assertNotNull(button)
                assertTrue(button!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                assertTrue("The closing animation did not finish", closed.await(5, TimeUnit.SECONDS))
                assertEquals(open, selected.get())
            }
        }
    }

    private fun waitForButton(label: String): AccessibilityNodeInfo? {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == label) return node
            for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        repeat(30) {
            val automation=instrumentation.uiAutomation
            if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
            val node=find(automation.rootInActiveWindow)
            generateSequence(node) { it.parent }.firstOrNull { it.isClickable }?.let { return it }
            Thread.sleep(100)
        }
        return null
    }
}
