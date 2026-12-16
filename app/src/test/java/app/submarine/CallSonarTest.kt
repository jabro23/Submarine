package app.submarine

import app.submarine.net.CallPhase
import app.submarine.ui.WaitingEffect
import app.submarine.ui.waitingEffect
import org.junit.Assert.assertEquals
import org.junit.Test

class CallSonarTest {
    @Test fun incomingRingsWhileOnlyConnectingShowsArcs() {
        assertEquals(WaitingEffect.RING, waitingEffect(CallPhase.INCOMING))
        assertEquals(WaitingEffect.STILL, waitingEffect(CallPhase.PERMISSION))
        assertEquals(WaitingEffect.CONNECT, waitingEffect(CallPhase.CONNECTING))
        assertEquals(WaitingEffect.SCAN, waitingEffect(CallPhase.OUTGOING))
        assertEquals(WaitingEffect.STILL, waitingEffect(CallPhase.ACTIVE))
        assertEquals(WaitingEffect.STILL, waitingEffect(CallPhase.ENDED))
    }
}
