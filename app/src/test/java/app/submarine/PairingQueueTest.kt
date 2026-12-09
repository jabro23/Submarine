package app.submarine

import app.submarine.core.codec
import app.submarine.push.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class PairingQueueTest {
    private fun request(contact:String,nonce:String=contact,expires:Long=300_000) =
        PendingPair("operator",contact,"",nonce=nonce,expires=expires)

    @Test fun pendingRequestsSurviveRestartAndAreApprovedInOrder() {
        val state=PairRecord().enqueue(request("a")).enqueue(request("b")).enqueue(request("c"))
        val restored=codec.decodeFromString<PairRecord>(codec.encodeToString(state))
        assertEquals(listOf("a","b","c"),restored.waiting.map { it.peer })
        assertEquals(restored,restored.decide("b",true,1))
        val approved=restored.decide("a",true,1)
        assertEquals("a",approved.operator?.peer)
        assertEquals(approved,approved.decide("b",true,2))
        val declined=approved.copy(operator=null).decide("b",false,2)
        assertEquals("declined",declined.operator?.reply)
        assertEquals(listOf("c"),declined.waiting.map { it.peer })
        assertEquals(declined,declined.enqueue(request("b")))
    }

    @Test fun aFullQueueAndRepeatedContactDoNotGrowTheQueue() {
        val original=PairRecord().enqueue(request("same","one"))
        assertEquals(original,original.enqueue(request("same","two")))
        val full=(1..30).fold(original) { queue,index -> queue.enqueue(request("$index")) }
        assertEquals(MAX_PAIRING_WAITING,full.waiting.size)
        assertEquals("same",full.waiting.first().peer)
    }

    @Test fun expirationFreesTheHeadAndProfileChangesClearPrivateState() {
        val waiting=PairRecord(requester=request("relay",expires=20))
            .enqueue(request("soon",expires=20)).enqueue(request("later",expires=200))
        val active=waiting.decide("soon",true,10)
        val expired=active.prune("operator","operator",signedIn=true,enabled=false,now=20)
        assertNull(expired.operator)
        assertNull(expired.requester)
        assertEquals("later",expired.decide("later",true,21).operator?.peer)
        assertEquals(PairRecord(),active.prune("operator","operator",signedIn=false,enabled=false,now=10))
        assertEquals(PairRecord(),active.prune("other","operator",signedIn=true,enabled=false,now=10))
    }

    @Test fun retriesBackOffStopAtTheBudgetAndResetOnlyAtTheNextStage() {
        var waiting=request("relay")
        var now=100L
        repeat(MAX_PAIRING_ATTEMPTS) {
            assertTrue(waiting.ready(now))
            waiting=waiting.attempted(now)
            assertFalse(waiting.ready(now))
            now=waiting.nextAttempt
        }
        assertFalse(waiting.ready(now))
        assertTrue(waiting.nextStage().ready(now))
        assertFalse(waiting.nextStage().ready(waiting.expires))
    }

    @Test fun aBackwardClockJumpCannotLeaveAnOldRequestWaitingIndefinitely() {
        val state=PairRecord(requester=request("relay",expires=500_000)).enqueue(request("phone",expires=500_000))
        assertEquals(state,state.prune("operator","operator",signedIn=true,enabled=false,now=200_000))
        assertEquals(PairRecord(),state.prune("operator","operator",signedIn=true,enabled=false,now=1))
    }
}
