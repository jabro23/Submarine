package app.submarine.net

import app.submarine.core.newId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectProbeCooldownTest {
    @Test fun activeAndIdleConversationsUseDifferentIntervals() {
        val last = 1_000L
        assertTrue(directProbeDue(null, last, active = true))
        assertFalse(directProbeDue(last, last + 299_999L, active = true))
        assertTrue(directProbeDue(last, last + 300_000L, active = true))
        assertFalse(directProbeDue(last, last + 599_999L, active = false))
        assertTrue(directProbeDue(last, last + 600_000L, active = false))
    }

    @Test fun anIssuedProofStillMatchesAnOfferAfterSlowCandidateGathering() {
        val proof = DirectReadiness(newId(), 1_000L, available = true)
        assertTrue(proof.canAcceptOffer(46_000))
        assertFalse(proof.canAcceptOffer(91_001))
        assertFalse(proof.copy(available = false).canAcceptOffer(46_000))
    }
}
