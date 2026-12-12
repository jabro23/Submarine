package app.submarine

import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.forcedOrientationForAngle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ForcedRotationDeviceTest {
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
