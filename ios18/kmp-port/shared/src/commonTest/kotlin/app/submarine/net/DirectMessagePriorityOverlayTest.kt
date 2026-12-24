package app.submarine.net

import app.submarine.core.DirectMessagePriority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectMessagePriorityOverlayTest {
    @Test fun explicitChoiceAndAutomaticRoutingUseTheAndroidPolicy() {
        assertFalse(DirectMessagePriority.WEBRTC.prefersYggdrasil(directWebRtc=false))
        assertTrue(DirectMessagePriority.YGGDRASIL.prefersYggdrasil(directWebRtc=true))
        assertFalse(DirectMessagePriority.AUTO.prefersYggdrasil(directWebRtc=true))
        assertTrue(DirectMessagePriority.AUTO.prefersYggdrasil(directWebRtc=false))
    }
    @Test fun betterRouteRequiresDurationAndFreshMeasurement() {
        val selector = AutoDirectRouteSelector()
        val rtc = DirectRouteObservation(true, DirectRouteQuality.sample(null, 150, 1000))
        val ygg = DirectRouteObservation(true, DirectRouteQuality.sample(null, 10, 2000))
        assertEquals(DirectRoute.WEBRTC, selector.choose("peer", rtc, DirectRouteObservation(false), 1000))
        assertEquals(DirectRoute.WEBRTC, selector.choose("peer", rtc, ygg, 2000))
        assertEquals(DirectRoute.WEBRTC, selector.choose("peer", rtc, ygg, 10000))
        val fresh = DirectRouteObservation(true, DirectRouteQuality.sample(ygg.quality, 10, 11000))
        assertEquals(DirectRoute.YGGDRASIL, selector.choose("peer", rtc, fresh, 11000))
        assertEquals(DirectRoute.WEBRTC, selector.choose("peer", rtc, DirectRouteObservation(false), 12000))
    }

    @Test fun claimsPreventConcurrentRouteHandover() {
        val claims = DirectMessageClaims()
        assertTrue(claims.acquire("peer", "one", DirectRoute.WEBRTC))
        assertFalse(claims.acquire("peer", "one", DirectRoute.WEBRTC))
        assertFalse(claims.acquire("peer", "two", DirectRoute.YGGDRASIL))
        assertTrue(claims.acquire("other", "two", DirectRoute.YGGDRASIL))
        claims.release("one", DirectRoute.WEBRTC)
        assertTrue(claims.acquire("peer", "three", DirectRoute.YGGDRASIL))
    }
}