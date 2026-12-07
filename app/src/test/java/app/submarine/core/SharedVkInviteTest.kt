package app.submarine.core

import app.submarine.net.VkTurnStatus
import org.junit.Assert.*
import org.junit.Test

class SharedVkInviteTest {
    @Test fun sharingIsLimitedToSelectedRecipientsOfOutgoingOffers() {
        val status = VkTurnStatus(sharing = true, shareWith = setOf("trusted"))
        assertTrue(status.sharesOnOffer("trusted", CallSignalKind.OFFER, incoming = false))
        assertFalse(status.sharesOnOffer("other", CallSignalKind.OFFER, incoming = false))
        assertFalse(status.sharesOnOffer("trusted", CallSignalKind.ANSWER, incoming = false))
        assertFalse(status.sharesOnOffer("trusted", CallSignalKind.OFFER, incoming = true))
        assertFalse(status.copy(sharing = false).sharesOnOffer("trusted", CallSignalKind.OFFER, incoming = false))
    }

    @Test fun onlyOutgoingOfferCarriesInvitationThroughExistingPacketField() {
        val invite=SharedVkInvite(8,"https://vk.ru/call/join/example_1234")
        val offer=CallSignal(callId=newId(),kind=CallSignalKind.OFFER,sharedInvite=invite)
        val packet=Packet(name="Test",status="",call=offer,data=invite.wireData())
        val wire=codec.encodeToString(Packet.serializer(),packet)
        assertFalse(wire.contains("sharedInvite"))
        val decoded=codec.decodeFromString(Packet.serializer(),wire)
        assertEquals(invite,decoded.callWithInvitation()?.sharedInvite)
        assertNull(decoded.copy(call=offer.copy(kind=CallSignalKind.ANSWER,sharedInvite=null)).callWithInvitation()?.sharedInvite)
        assertNull(decoded.copy(call=null).callWithInvitation())
    }
    @Test fun handlesUpdatesAndWithdrawals() {
        val link="https://vk.ru/call/join/example_1234"
        assertEquals(SharedVkInvite(2,link),parseSharedVkInvite("vk-invite/2/$link"))
        assertEquals(SharedVkInvite(3,""),parseSharedVkInvite("vk-invite/3/"))
    }
    @Test fun rejectsUnrelatedAndMalformedData() {
        listOf(null,"10","vk-invite/2","vk-invite/0/","vk-invite/5/https://example.org/call/join/example_1234")
            .forEach { assertNull(parseSharedVkInvite(it)) }
    }
}
