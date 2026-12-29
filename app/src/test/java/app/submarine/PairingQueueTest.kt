package app.submarine

import app.submarine.core.codec
import app.submarine.push.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class PairingQueueTest {
    private fun request(contact:String,nonce:String=contact,expires:Long=300_000) =
        PendingPair("operator",contact,"",nonce=nonce,expires=expires)

    @Test fun onlyConfirmedManualReviewsTriggerNotifications() {
        val first=request("ios").copy(relayQueued=true,submitted=true)
        val state=PairRecord(waiting=listOf(first,request("android")))
        assertNull(state.needingReview(emptySet(),0))
        assertEquals(first,state.needingReview(setOf("ios"),1))
        assertNull(state.needingReview(setOf("android"),1))
        assertNull(state.copy(waiting=listOf(first.copy(reply="approved"))).needingReview(setOf("ios"),1))
        assertNull(state.copy(waiting=listOf(first,first.copy(nonce="other"))).needingReview(null,1))
    }

    @Test fun newerRequestReplacesAnOlderRequestForTheSameContact() {
        val first=request("a","first",300_000)
        val second=request("a","second",400_000)
        val replacement=PairRecord().enqueue(first).moveToRelay(1).enqueue(second)
        assertNull(replacement.operator)
        assertEquals(listOf(second),replacement.waiting)
        assertEquals(replacement,replacement.enqueue(first))
    }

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
        val now=200_000L
        val expires=now+PAIRING_TTL
        val state=PairRecord(requester=request("relay",expires=expires)).enqueue(request("phone",expires=expires))
        assertEquals(state,state.prune("operator","operator",signedIn=true,enabled=false,now=200_000))
        assertEquals(PairRecord(),state.prune("operator","operator",signedIn=true,enabled=false,now=1))
    }

    @Test fun submittedRequestsReleaseTheMailboxAndKeepTheirOwnReplies() {
        val first=PairRecord().enqueue(request("a")).enqueue(request("b")).moveToRelay(1)
        val pending=first.copy(operator=first.operator!!.copy(submitted=true)).deferOperator(2)
        val second=pending.moveToRelay(3)
        assertEquals("b",second.operator?.nonce)
        val answered=second.takeReply("a","signed-ticket",4)
        assertEquals("a",answered.operator?.nonce)
        assertEquals("signed-ticket",answered.operator?.reply)
        assertEquals(listOf("b"),answered.waiting.map { it.nonce })
    }

    @Test fun serverQueueCanKeepOneForwardedRequestPendingAcrossRestart() {
        val original=PairRecord().enqueue(request("a")).enqueue(request("b"))
        val forwarded=original.moveToRelay(1)
        assertTrue(forwarded.operator!!.relayQueued)
        assertEquals(listOf("b"),forwarded.waiting.map { it.peer })
        val restored=codec.decodeFromString<PairRecord>(codec.encodeToString(forwarded))
        assertEquals(restored,restored.moveToRelay(2))
        val rejected=restored.decide("a",false,2)
        assertEquals("reject",rejected.operator!!.decision)
        assertTrue(rejected.operator.reply.isEmpty())
        assertEquals(rejected,rejected.decide("a",true,3))
    }
}
