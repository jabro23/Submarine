package app.submarine.core

import android.content.pm.ActivityInfo
import android.view.Surface
import app.submarine.ui.displayTurnDegrees
import app.submarine.ui.forcedOrientationForAngle
import app.submarine.ui.helmTurnStartDelayMillis
import app.submarine.ui.requestedScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenRotationPolicyTest {
    @Test fun helmStartsDuringTheLastPartOfTheSystemRotation() {
        assertEquals(260L,helmTurnStartDelayMillis(333,1f))
        assertEquals(130L,helmTurnStartDelayMillis(333,.5f))
        assertEquals(338L,helmTurnStartDelayMillis(433,1f))
        assertEquals(0L,helmTurnStartDelayMillis(333,0f))
    }

    @Test fun helmTurnsWithTheDisplayAlongTheShorterArc() {
        assertEquals(90,displayTurnDegrees(Surface.ROTATION_0,Surface.ROTATION_90))
        assertEquals(-90,displayTurnDegrees(Surface.ROTATION_0,Surface.ROTATION_270))
        assertEquals(90,displayTurnDegrees(Surface.ROTATION_270,Surface.ROTATION_0))
        assertEquals(-90,displayTurnDegrees(Surface.ROTATION_90,Surface.ROTATION_0))
        assertEquals(180,displayTurnDegrees(Surface.ROTATION_0,Surface.ROTATION_180))
        assertEquals(0,displayTurnDegrees(Surface.ROTATION_180,Surface.ROTATION_180))
    }

    @Test fun followsSystemRotationByDefault() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_USER,codec.decodeFromString<VaultState>("{}").requestedScreenOrientation)
    }

    @Test fun oldEnabledSettingUsesSystemRotation() {
        val saved=codec.decodeFromString<VaultState>("""{"autoRotateScreen":true}""")
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_USER,saved.requestedScreenOrientation)
    }

    @Test fun forceRotationRequiresAutoRotation() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            VaultState(autoRotateScreen=false,forceAutoRotateScreen=true).requestedScreenOrientation)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
            VaultState(autoRotateScreen=true,forceAutoRotateScreen=true).requestedScreenOrientation)
    }

    @Test fun forcedRotationFollowsTheSensorInBothNaturalOrientations() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,forcedOrientationForAngle(359,false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,forcedOrientationForAngle(90,false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,forcedOrientationForAngle(270,false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,forcedOrientationForAngle(0,true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,forcedOrientationForAngle(90,true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,forcedOrientationForAngle(270,true))
    }

    @Test fun forcedRotationDoesNotChangeForFlatOrDiagonalPositions() {
        assertNull(forcedOrientationForAngle(-1,false))
        assertNull(forcedOrientationForAngle(45,false))
        assertNull(forcedOrientationForAngle(135,false))
    }
}
