package app.submarine.ui

import app.submarine.data.estimateMusicTempo
import org.junit.Assert.*
import org.junit.Test

class DanceMotionTest {
    @Test fun estimatesPulseFromAWindowAndRejectsSilence() {
        for(period in listOf(20,25,30,35)) {
            val levels=FloatArray(600) { if(it%period<3) .6f else .05f }
            assertEquals(3000f/period,checkNotNull(estimateMusicTempo(levels)),1f)
        }
        assertNull(estimateMusicTempo(FloatArray(600)))
    }

    @Test fun tempoChangesDoNotResetChoreographyAndSeekRepositionsIt() {
        val clock=DanceClock()
        for(i in 0..50) clock.update(i*100,120f)
        assertEquals(10.2f,clock.update(5100,120f),.001f)
        assertEquals(10.35f,clock.update(5200,90f),.001f)
        assertEquals(1.5f,clock.update(1000,90f),.001f)
    }
}
