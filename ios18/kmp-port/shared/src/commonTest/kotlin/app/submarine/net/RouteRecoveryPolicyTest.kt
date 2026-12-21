package app.submarine.net

import kotlin.test.*

class RouteRecoveryPolicyTest {
    @Test fun focusedWebRtcRecoveryIsBounded() {
        val last=10_000L
        listOf(2_000L,4_000L,8_000L,16_000L,30_000L).forEachIndexed { index,delay ->
            assertFalse(directProbeDue(last,last+delay-1,true,true,index+1))
            assertTrue(directProbeDue(last,last+delay,true,true,index+1))
        }
        assertFalse(directProbeDue(last,last+299_999,true,true,6))
        assertTrue(directProbeDue(last,last+300_000,true,true,6))
        assertFalse(directProbeDue(last,last+599_999,false))
        assertTrue(directProbeDue(last,last+600_000,false))
    }

    @Test fun yggRecoveryUsesFocusAndPreviouslyVerifiedRoute() {
        assertEquals(2_000L,yggRouteRetryDelay(5,true,false,false))
        assertEquals(60_000L,yggRouteRetryDelay(1,false,false,false))
        assertEquals(listOf(2_000L,4_000L,8_000L,16_000L,30_000L),
            (1..5).map { yggRouteRetryDelay(it,false,true,false) })
        assertEquals(30_000L,yggRouteRetryDelay(6,false,false,true))
        val now=1_000_000L
        assertTrue(yggRecentFocusedActivity(now,now-120_000))
        assertFalse(yggRecentFocusedActivity(now,now-120_001))
        assertTrue(yggRecentFocusedActivity(now,now+60_000))
        assertFalse(yggRecentFocusedActivity(now,now+60_001))
    }

    @Test fun callFreshTextAndReadinessShareAReceiveBatch() {
        val call="call-0-fixture.bin"
        val texts=(1..10).map { "text-$it.bin" }
        val signal="direct-link.bin"
        val proof="capabilities-direct-proof.bin"
        val ordered=listOf(call)+texts+listOf(proof,signal)
        assertEquals(listOf(call,texts[0],signal,proof,texts[1],texts[2]), prioritizedDiskReceiveBatch(ordered,6))
        assertEquals(texts.take(6),prioritizedDiskReceiveBatch(texts,6))
    }

    @Test fun idleDiskPollingRemainsBounded() {
        assertEquals(1_500L,diskIdlePollLimit(true,60))
        assertEquals(10_000L,diskIdlePollLimit(false,2))
        assertEquals(15_000L,diskIdlePollLimit(false,15))
        assertEquals(60_000L,diskIdlePollLimit(false,60))
    }
}
