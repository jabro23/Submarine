package app.submarine.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RtcPolicyTest {
    @Test
    fun relayAndDirectNegotiationRespectEachPeersPolicy() {
        assertFalse(relayOnly(restricted = false, incoming = false, hasTurn = true))
        assertTrue(relayOnly(restricted = true, incoming = false, hasTurn = false))
        assertEquals(IncomingIce.DIRECT, incomingIce(false, true, false, true))
        assertEquals(IncomingIce.LOCAL_VK, incomingIce(false, true, true, true))
        assertEquals(IncomingIce.RESTRICTED, incomingIce(true, true, true, true))
    }

    @Test
    fun hintsContainOnlyKnownPublicServers() {
        val sdp = "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        assertEquals(publicStun, readStunHints(withStunHints(sdp)))
        assertEquals(emptyList(), readStunHints("a=x-submarine-stun:stun:private.example:3478"))
    }

    @Test
    fun normalizeAndRankStunEndpoints() {
        val first = publicStun[0]
        val second = publicStun[1]
        assertEquals(first, normalizeStun("STUN.CLOUDFLARE.COM"))
        assertNull(normalizeStun("example.org:0"))
        assertNull(normalizeStun("https://example.org"))
        assertEquals(first, prioritizedStun(first, emptyList(), null, false).first())
        assertEquals(second, prioritizedStun(first, emptyList(), null, false, mapOf(first to 50, second to 15)).first())
    }
}
