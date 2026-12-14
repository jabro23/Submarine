package app.submarine.net

import app.submarine.core.Event
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class RtcQueueTest {
    @Test fun lastWorkingPublicServerSurvivesRemoteHintsAndRespectsCustomPriority() {
        val last=publicStun.last()
        val times=mapOf(last to 54L,publicStun[1] to 16L,publicStun[0] to 32L)
        assertEquals(listOf(publicStun[1],publicStun[0],last),prioritizedStun(last,emptyList(),null,false,times).take(3))
        val own="stun:my.example:3478"
        assertEquals(last,prioritizedStun(last,publicStun.take(1),own,false).first())
        assertEquals(listOf(own,last),prioritizedStun(last,emptyList(),own,true).take(2))
        assertEquals(publicStun,prioritizedStun("stun:obsolete",listOf(own),null,false))
    }

    @Test fun callerRelayDoesNotForceReceiverRelay() {
        assertFalse(relayOnly(false,false,true))
        assertFalse(relayOnly(false,true,false))
        assertTrue(relayOnly(false,true,true))
        assertTrue(relayOnly(true,false,true))
        assertEquals(IncomingIce.DIRECT,incomingIce(false,false,false,true))
        assertEquals(IncomingIce.DIRECT,incomingIce(false,true,false,true))
        assertEquals(IncomingIce.DIRECT,incomingIce(false,true,true,false))
        assertEquals(IncomingIce.LOCAL_VK,incomingIce(false,true,true,true))
        assertEquals(IncomingIce.RESTRICTED,incomingIce(true,true,true,false))
    }
    @Test fun oldBacklogKeepsPublicationUntilReceipt() {
        val events=List(3500) { Event(id="$it",chatId="peer",origin="me") }
        val published=events.drop(1).mapTo(hashSetOf()) { it.id }
        val deadlines=events.associate { it.id to it.id.toLong() }
        assertEquals("1",nextUnconfirmed(events,published,deadlines,4000,0)?.id)
        assertNull(nextUnconfirmed(events,published,deadlines,4000,4001))
        assertNull(nextUnconfirmed(events,published,deadlines,0,0))
        assertEquals(3499,published.size)
    }
    @Test fun offerHintsOnlyUsePublicServers() {
        val sdp="v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        assertEquals(publicStun,readStunHints(withStunHints(sdp)))
        assertTrue(readStunHints(sdp).isEmpty())
        assertTrue(readStunHints("a=x-submarine-stun:stun:127.0.0.1:3478").isEmpty())
        assertEquals("stun:stun.example.org:3478",normalizeStun(" STUN.EXAMPLE.ORG "))
        listOf("stun:","host:65536","host:0","foo@bar","https://host","a..b").forEach { assertNull(normalizeStun(it)) }
    }
    @Test fun bindingMustMatchChallenge() {
        val id=ByteArray(12) { it.toByte() }
        val reply=ByteBuffer.allocate(20).putInt(0x01010000).putInt(0x2112A442).put(id).array()
        assertTrue(validBindingReply(reply,20,id))
        assertFalse(validBindingReply(reply,19,id))
        assertFalse(validBindingReply(reply,20,ByteArray(12)))
        reply[0]=0
        assertFalse(validBindingReply(reply,20,id))
    }
}
