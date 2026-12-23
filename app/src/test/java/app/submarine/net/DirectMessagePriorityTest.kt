package app.submarine.net

import app.submarine.core.DirectMessagePriority
import app.submarine.core.VaultState
import app.submarine.core.codec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMessagePriorityTest {
    @Test fun directGraceIsBoundedEvenWhenTheClockMovesBackwards() {
        assertTrue(waitForDirectWindow(0,true))
        assertTrue(waitForDirectWindow(3000,true))
        assertTrue(!waitForDirectWindow(3001,true))
        assertTrue(!waitForDirectWindow(-1,true))
        assertTrue(!waitForDirectWindow(100,false))
    }

    @Test fun autoIsPreferredByDefaultAndSavedWebRtcChoiceIsRespected() {
        assertEquals(DirectMessagePriority.AUTO,codec.decodeFromString(VaultState.serializer(),"{}").directMessagePriority)
        val saved=codec.encodeToString(VaultState.serializer(),VaultState(directMessagePriority=DirectMessagePriority.WEBRTC))
        assertEquals(DirectMessagePriority.WEBRTC,codec.decodeFromString(VaultState.serializer(),saved).directMessagePriority)
    }

    @Test fun senderTriesItsSelectedRouteBeforeTheFallback()=runBlocking<Unit> {
        for(preferred in DirectRoute.entries) {
            val alternate=if(preferred==DirectRoute.WEBRTC) DirectRoute.YGGDRASIL else DirectRoute.WEBRTC
            val calls=mutableListOf<DirectRoute>()
            fun attempt(route:DirectRoute):Boolean {
                calls+=route
                return route==alternate
            }
            assertTrue(sendPreferredDirectMessage(preferred,
                webRtc={ attempt(DirectRoute.WEBRTC) },yggdrasil={ attempt(DirectRoute.YGGDRASIL) }))
            assertEquals(listOf(preferred,alternate),calls)
        }
        assertEquals(DirectRoute.WEBRTC,DirectMessagePriority.WEBRTC.manualRoute())
        assertEquals(DirectRoute.YGGDRASIL,DirectMessagePriority.YGGDRASIL.manualRoute())
        assertEquals(null,DirectMessagePriority.AUTO.manualRoute())
    }

    @Test fun successOnThePreferredRouteDoesNotSendAgain()=runBlocking<Unit> {
        assertTrue(sendPreferredDirectMessage(DirectRoute.YGGDRASIL,
            webRtc={ error("WebRTC must be skipped when Yggdrasil accepts the event") },yggdrasil={ true }))
    }

    private fun route(rtt:Double,time:Long,jitter:Double=0.0,failures:Int=0)=
        DirectRouteObservation(true,DirectRouteQuality(rtt,jitter,time,failures))

    private val unavailable=DirectRouteObservation(false)

    @Test fun autoUsesTheBetterMeasuredRouteWithoutFavoringEitherProtocol() {
        val selector=AutoDirectRouteSelector()
        assertEquals(DirectRoute.YGGDRASIL,selector.choose("a",route(210.0,100),route(38.0,100),100))
        assertEquals(DirectRoute.WEBRTC,selector.choose("b",route(40.0,100),route(160.0,100),100))
        assertEquals(DirectRoute.WEBRTC,selector.choose("c",route(55.0,100),route(45.0,100,jitter=40.0),100))
    }

    @Test fun autoSwitchesOnlyAfterASecondBetterMeasurementAndCanSwitchBack() {
        val selector=AutoDirectRouteSelector()
        assertEquals(DirectRoute.YGGDRASIL,selector.choose("peer",unavailable,route(90.0,0),0))
        assertEquals(DirectRoute.YGGDRASIL,selector.choose("peer",route(30.0,1_000),route(90.0,1_000),1_000))
        // Reading the same measurements repeatedly is not a new quality confirmation.
        assertEquals(DirectRoute.YGGDRASIL,selector.choose("peer",route(30.0,1_000),route(90.0,1_000),10_000))
        assertEquals(DirectRoute.WEBRTC,selector.choose("peer",route(30.0,11_000),route(90.0,11_000),11_000))
        assertEquals(DirectRoute.WEBRTC,selector.choose("peer",route(100.0,20_000),route(95.0,20_000),20_000))
        assertEquals(DirectRoute.WEBRTC,selector.choose("peer",route(100.0,21_000,failures=1),route(45.0,21_000),21_000))
        assertEquals(DirectRoute.YGGDRASIL,selector.choose("peer",route(300.0,30_000),route(45.0,30_000),30_000))
    }

    @Test fun autoFallsBackWhenCurrentRouteDisappearsAndIgnoresOldMeasurements() {
        val selector=AutoDirectRouteSelector()
        assertEquals(DirectRoute.WEBRTC,selector.choose("peer",route(20.0,0),route(70.0,0),0))
        assertEquals(DirectRoute.WEBRTC,selector.choose("peer",route(30.0,62_000),route(1.0,0),62_000))
        assertEquals(DirectRoute.YGGDRASIL,selector.choose("peer",unavailable,route(70.0,63_000),63_000))
        assertEquals(null,selector.choose("peer",unavailable,unavailable,64_000))
    }

    @Test fun routeSamplesReflectJitterAndDeliveryFailures() {
        val first=DirectRouteQuality.sample(null,40,1_000)
        val second=DirectRouteQuality.sample(first,140,11_000)
        assertTrue(second.rttMs>first.rttMs)
        assertTrue(second.jitterMs>0)
        val failed=DirectRouteQuality.failed(second,12_000)
        assertTrue(failed.score>second.score)
        val recovered=DirectRouteQuality.sample(failed,40,22_000)
        assertTrue(recovered.score<failed.score)
    }

    @Test fun routeHandoverWaitsForOutstandingMessagesToTheSamePeer() {
        val claims=DirectMessageClaims()
        assertTrue(claims.acquire("a","one",DirectRoute.WEBRTC))
        assertTrue(!claims.acquire("a","one",DirectRoute.YGGDRASIL))
        assertTrue(!claims.acquire("a","two",DirectRoute.YGGDRASIL))
        assertTrue(claims.acquire("b","three",DirectRoute.YGGDRASIL))
        claims.release("one",DirectRoute.YGGDRASIL)
        assertTrue(!claims.acquire("a","two",DirectRoute.YGGDRASIL))
        claims.release("one",DirectRoute.WEBRTC)
        assertTrue(claims.acquire("a","two",DirectRoute.YGGDRASIL))
    }
}
