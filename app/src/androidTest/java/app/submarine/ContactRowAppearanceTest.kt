package app.submarine

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.paletteGlassColor
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactRowAppearanceTest {
    @Test fun switchingBackgroundPreservesCompactContactContent() {
        val backgroundsEnabled = mutableStateOf(false)
        val background = 0xfffcf4fa.toInt()
        val card = 0xff38516b.toInt()
        var sampleX = 0
        var sampleY = 0
        var height = 0f
        var cardTint = card
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = lightColorScheme(surfaceContainer = Color(card))) {
                        val view = LocalView.current
                        cardTint = paletteGlassColor(Color(card)).toArgb()
                        Box(Modifier.fillMaxSize().background(Color(background))) {
                            Box(Modifier.onGloballyPositioned {
                                val bounds = it.boundsInWindow()
                                val screen = IntArray(2).also(view::getLocationOnScreen)
                                val window = IntArray(2).also(view::getLocationInWindow)
                                sampleX = (bounds.right - bounds.width * .15f).toInt() + screen[0] - window[0]
                                sampleY = bounds.center.y.toInt() + screen[1] - window[1]
                                height = bounds.height
                            }) {
                                ChatRow("Контакт", "Последнее сообщение", saved = false, online = false,
                                    compact = true, opacity = 1f, showBackground = backgroundsEnabled.value) {}
                            }
                        }
                    }
                }
            }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun sample(): Pair<Int, Float> {
                var coordinates = Triple(0, 0, 0f)
                scenario.onActivity { coordinates = Triple(sampleX, sampleY, height) }
                val screenshot = checkNotNull(automation.takeScreenshot())
                return try {
                    screenshot.getPixel(coordinates.first, coordinates.second) to coordinates.third
                } finally {
                    screenshot.recycle()
                }
            }
            fun assertColorNear(expected: Int, actual: Int) {
                for (offset in listOf(0, 8, 16)) {
                    val expectedChannel = (expected ushr offset) and 255
                    val actualChannel = (actual ushr offset) and 255
                    assertTrue("Expected ${expected.toUInt().toString(16)}, got ${actual.toUInt().toString(16)}",
                        abs(expectedChannel - actualChannel) <= 16)
                }
            }
            Thread.sleep(450)
            val hidden = sample()
            assertColorNear(background, hidden.first)
            scenario.onActivity { backgroundsEnabled.value = true }
            Thread.sleep(450)
            val editing = sample()
            assertColorNear(cardTint, editing.first)
            assertTrue(editing.second > hidden.second)
            scenario.onActivity { backgroundsEnabled.value = false }
            Thread.sleep(450)
            val hiddenAgain = sample()
            assertColorNear(background, hiddenAgain.first)
            assertEquals(hidden.second, hiddenAgain.second)
        }
    }
}
