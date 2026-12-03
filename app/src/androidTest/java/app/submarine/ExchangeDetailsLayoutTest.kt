package app.submarine

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Event
import app.submarine.core.VaultState
import app.submarine.ui.ExchangeDetails
import org.junit.Assert.*
import org.junit.Test

class ExchangeDetailsLayoutTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null || node.text?.toString() == text) return node
        for (i in 0 until node.childCount) find(node.getChild(i), text)?.let { return it }
        return null
    }

    private fun bounds(text: String, expected: Rect? = null): Rect {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            val node = find(instrumentation.uiAutomation.rootInActiveWindow, text)
            if (node != null) {
                val rect = Rect().also { node.getBoundsInScreen(it) }
                if (expected == null || rect == expected) return rect
            }
            SystemClock.sleep(80)
        }
        throw AssertionError("Элемент не найден: " + text)
    }

    @Test fun deliveryCountAndListStayAlignedWithLargeText() {
        val app = instrumentation.targetContext.applicationContext as SubmarineApp
        val events = listOf("Первое сообщение", "Второе сообщение").map { Event(chatId = "test", origin = "self", text = it) }
        val uploaded = mutableStateOf(emptySet<String>())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                    MaterialTheme { ExchangeDetails(VaultState(), events, uploaded.value, app.disk, {}, {}, {}) }
                }
            } }
            val label = bounds("Ожидают доставки")
            val count = bounds("0")
            assertTrue(count.left >= label.right && count.centerY() in label.top..label.bottom)
            val close = bounds("Закрыть")
            val first = bounds("Первое сообщение")
            scenario.onActivity { uploaded.value = events.map { it.id }.toSet() }
            bounds("На Диске · ждёт подтверждения")
            assertEquals(close, bounds("Закрыть"))
            assertEquals(label, bounds("Ожидают доставки"))
            assertEquals(first, bounds("Первое сообщение"))
            val dataTab = bounds("Данные")
            val serviceTab = bounds("Служебные")
            assertEquals(dataTab.height(), serviceTab.height())
            fun tap(rect: Rect) {
                instrumentation.uiAutomation.executeShellCommand(
                    "input tap ${rect.centerX()} ${rect.centerY()}"
                ).use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
            }
            tap(serviceTab)
            bounds("Передаются вложения · " + app.disk.queueSnapshot().attachments.size)
            tap(dataTab)
            bounds("Первое сообщение", expected = first)
        }
    }
}
