package app.submarine

import android.graphics.Color as Pixel
import android.view.WindowInsets
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.PopupGlassSource
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.LocalPopupGlassSource
import app.submarine.ui.RecentPhotoPanel
import app.submarine.ui.captureScrolledBackdrop
import app.submarine.ui.rememberScrolledBackdrop
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class RecentPhotoPanelTest {
    @Test fun panelSurfaceCoversNavigationInsetWithAndWithoutGlass() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val glass = mutableStateOf(false)
        val navHeight = AtomicInteger()
        val buttonBottom = AtomicInteger()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                navHeight.set(activity.window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0)
                val green = Color(0xFF21C85A)
                activity.setContent {
                    val backdrop = rememberScrolledBackdrop(true)
                    Box(Modifier.fillMaxSize().captureScrolledBackdrop(backdrop).background(Color.Red))
                    MaterialTheme(colorScheme = lightColorScheme(surface = green, surfaceContainer = green,
                        surfaceContainerLow = green, surfaceContainerHigh = green)) {
                        CompositionLocalProvider(LocalBlurRadius provides 14f, LocalPopupGlassSource provides PopupGlassSource.SCREEN) {
                            RecentPhotoPanel(onDismiss = {}, scrolledBackdrop = backdrop.takeIf { glass.value }) {
                                Box(Modifier.weight(1f))
                                Box(Modifier.fillMaxWidth().height(40.dp).onGloballyPositioned { coordinates ->
                                    buttonBottom.set(coordinates.localToScreen(androidx.compose.ui.geometry.Offset(0f, coordinates.size.height.toFloat())).y.toInt())
                                }) { Text("Fixture") }
                            }
                        }
                    }
                }
            }
            assumeTrue("Device must have a visible bottom navigation inset", navHeight.get() > 0)
            for (enabled in listOf(false, true)) {
                scenario.onActivity { glass.value = enabled }
                instrumentation.waitForIdleSync()
                Thread.sleep(800)
                val screenshot = instrumentation.uiAutomation.takeScreenshot()
                try {
                    val topOfNavigation = screenshot.height - navHeight.get()
                    val x = screenshot.width / 4
                    val panel = screenshot.getPixel(x, topOfNavigation - 4)
                    val underNavigation = screenshot.getPixel(x, topOfNavigation + navHeight.get() / 2)
                    assertTrue("Panel is missing above navigation (glass=$enabled)", Pixel.green(panel) > Pixel.red(panel) + 60)
                    assertTrue("Panel surface stops above navigation (glass=$enabled)",
                        Pixel.green(underNavigation) > Pixel.red(underNavigation) + 60)
                    assertTrue("Controls are under the navigation bar (glass=$enabled)",
                        buttonBottom.get() in 1..(topOfNavigation + 1))
                } finally {
                    screenshot.recycle()
                }
            }
        }
    }
}
