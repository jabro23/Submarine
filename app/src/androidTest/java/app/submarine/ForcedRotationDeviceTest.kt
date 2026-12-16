package app.submarine

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.forcedOrientationForAngle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ForcedRotationDeviceTest {
    @Test fun disablingAppRotationReturnsToPortraitAndSurvivesRecreation() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".audit3101"))
        val repository=(context.applicationContext as SubmarineApp).repository
        runBlocking { withTimeout(10_000) { repository.ready.first { it } } }
        val previous=repository.state.value
        try {
            runBlocking {
                repository.forceAutoRotateScreen(false)
                repository.autoRotateScreen(true)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun awaitOrientation(request:Int,orientation:Int?=null) {
                    val deadline=SystemClock.uptimeMillis()+5_000
                    var matched=false
                    while(!matched && SystemClock.uptimeMillis()<deadline) {
                        scenario.onActivity { activity ->
                            matched=activity.requestedOrientation==request &&
                                (orientation==null || activity.resources.configuration.orientation==orientation)
                        }
                        if(!matched) SystemClock.sleep(80)
                    }
                    assertTrue("Expected orientation request $request and configuration $orientation",matched)
                }

                awaitOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_USER)
                scenario.onActivity { it.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                awaitOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,Configuration.ORIENTATION_LANDSCAPE)
                runBlocking { repository.autoRotateScreen(false) }
                awaitOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,Configuration.ORIENTATION_PORTRAIT)
                scenario.recreate()
                awaitOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,Configuration.ORIENTATION_PORTRAIT)
            }
        } finally {
            runBlocking {
                repository.autoRotateScreen(previous.autoRotateScreen)
                repository.forceAutoRotateScreen(previous.forceAutoRotateScreen)
            }
        }
    }

    @Test fun explicitOrientationRequestsRotateTheDisplayUnderSystemLock() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val display=checkNotNull(context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
        fun systemRotationMode() =
            Settings.System.getInt(context.contentResolver,Settings.System.ACCELEROMETER_ROTATION,0)
        assumeTrue("Run with Android auto-rotate off",systemRotationMode()==0)
        val naturalLandscape=display.mode.physicalWidth>display.mode.physicalHeight
        val portraitAngle=if(naturalLandscape) 90 else 0
        val landscapeAngle=if(naturalLandscape) 0 else 270
        val size=Point()

        fun isLandscape():Boolean {
            display.getRealSize(size)
            return size.x>size.y
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val initialLandscape=isLandscape()
            fun assertRotation(landscape:Boolean) {
                val angle=if(landscape) landscapeAngle else portraitAngle
                scenario.onActivity { it.requestedOrientation=checkNotNull(forcedOrientationForAngle(angle,naturalLandscape)) }
                val deadline=SystemClock.uptimeMillis()+6_000
                while(isLandscape()!=landscape && SystemClock.uptimeMillis()<deadline) SystemClock.sleep(120)
                assertEquals("Android rotated the actual display",landscape,isLandscape())
                assertEquals("System auto-rotate stayed off",0,systemRotationMode())
            }
            assertTrue("The display has measurable bounds",size.x>0 && size.y>0)
            assertRotation(!initialLandscape)
            assertRotation(initialLandscape)
        }
    }
}
