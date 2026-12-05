package app.submarine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.GlassStyle
import app.submarine.core.VideoPortholeStyle
import app.submarine.ui.HeldCircleHost
import app.submarine.ui.LoadedWallpaper
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.LocalCardBackdrop
import app.submarine.ui.LocalGlassStyle
import app.submarine.ui.SceneWallpaper
import app.submarine.ui.WallpaperBackdrop
import app.submarine.ui.VideoCircleControls
import app.submarine.ui.VideoCircleRecording
import app.submarine.ui.cardBackdrop
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiquidGlassTest {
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
