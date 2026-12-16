package app.submarine

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.submarine.ui.avoidVideoPingOverlap
import app.submarine.ui.dragVideoPing
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPingCollisionTest {
    private val bounds=Rect(12f,12f,292f,552f)
    private val cameraObstacle=Rect(180f,120f,350f,300f)

    @Test fun cameraMovingOverTheBadgePushesItToTheNearestFreeEdge() {
        assertEquals(Offset(270f,120f),
            avoidVideoPingOverlap(Offset(270f,134f),bounds,cameraObstacle))
    }

    @Test fun theBadgeStopsAtTheCameraAndCanSlideAlongItsEdge() {
        var position=dragVideoPing(Offset(270f,40f),Offset(0f,320f),bounds,cameraObstacle)
        assertEquals(Offset(270f,120f),position)
        repeat(15) { position=dragVideoPing(position,Offset(0f,5f),bounds,cameraObstacle) }
        assertEquals(Offset(270f,120f),position)
        position=dragVideoPing(position,Offset(-100f,0f),bounds,cameraObstacle)
        assertEquals(Offset(170f,120f),position)
        assertEquals(Offset(170f,320f),dragVideoPing(position,Offset(0f,200f),bounds,cameraObstacle))
    }

    @Test fun draggingAwayFromTheCameraMovesImmediately() {
        assertEquals(Offset(177f,220f),
            dragVideoPing(Offset(180f,220f),Offset(-3f,0f),bounds,cameraObstacle))
    }
}
