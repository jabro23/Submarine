package app.submarine

import app.submarine.ui.videoCircleTextureRotation
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoCircleRotationTest {
    @Test fun selfieSensorRotatesCorrectlyInEitherLandscapeDirection() {
        assertEquals(180,videoCircleTextureRotation(270,90,false))
        assertEquals(0,videoCircleTextureRotation(270,270,false))
        assertEquals(270,videoCircleTextureRotation(270,0,false))
    }

    @Test fun rearCameraAndPreRotatedBuffersKeepTheirOrientation() {
        assertEquals(0,videoCircleTextureRotation(90,90,false))
        assertEquals(180,videoCircleTextureRotation(90,270,false))
        assertEquals(270,videoCircleTextureRotation(270,90,true))
        assertEquals(90,videoCircleTextureRotation(270,270,true))
    }
}
