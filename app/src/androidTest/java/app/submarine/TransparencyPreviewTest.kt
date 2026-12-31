package app.submarine

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.VaultState
import app.submarine.ui.*
import org.junit.Assert.*
import org.junit.Test

class TransparencyPreviewTest {
    @Test fun sliderChangesKeepPreviewSize() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val repo=app.submarine.data.Repository(ins.targetContext)
        val blur=mutableFloatStateOf(0f)
        val opacity=mutableFloatStateOf(1f)
        var size=IntSize.Zero
        var top=0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                SubmarineTheme(dark=true) {
                    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                        Box(Modifier.fillMaxWidth().onGloballyPositioned {
                            size=it.size
                            top=it.positionOnScreen().y.toInt()
                        }) {
                            TransparencyPreview(repo,VaultState(interfaceBlurEnabled=true),blur.floatValue,opacity.floatValue,.7f)
                        }
                    }
                }
            } }
            Thread.sleep(1500)
            val first=size
            assertTrue(first.height>0)
            for(value in listOf(0f,12f,24f)) {
                scenario.onActivity { blur.floatValue=value; opacity.floatValue=1f-value/30f }
                Thread.sleep(800)
                assertEquals(first,size)
                val frame=ins.uiAutomation.takeScreenshot()
                val preview=android.graphics.Bitmap.createBitmap(frame,0,top,size.width,size.height)
                java.io.File(ins.targetContext.cacheDir,"preview-${value.toInt()}.png").outputStream().use {
                    preview.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                }
            }
        }
    }
}
