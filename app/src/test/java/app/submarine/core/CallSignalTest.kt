package app.submarine.core
import org.junit.Assert.*
import org.junit.Test

class CallSignalTest {
    @Test fun staleAndMalformedSignalingIsRejected() {
        val now = 1000000L
        val signal = CallSignal(callId = newId(),kind = CallSignalKind.OFFER,createdAt = now)
        assertTrue(validCallSignal(signal,now))
        assertTrue(validCallSignal(signal.copy(createdAt = now-CALL_RING_TIMEOUT_MS),now))
        assertFalse(validCallSignal(signal.copy(createdAt = now-CALL_SIGNAL_TTL_MS-1),now))
        assertFalse(validCallSignal(signal.copy(createdAt = now+15001),now))
        assertFalse(validCallSignal(signal.copy(callId = "broken"),now))
        assertFalse(validCallSignal(signal.copy(body = "x".repeat(65537)),now))
    }
    @Test fun replySurvivesRoundTripWithAttachmentName() {
        val original = Event(chatId = "peer",origin = "self",text = "")
        val reply = Event(chatId = "peer",origin = "peer",text = "Ответ",replyTo = ReplyReference(original.messageId,original.origin,"","photo.jpg"))
        validateEvent(reply)
        val decoded = codec.decodeFromString(Event.serializer(),codec.encodeToString(Event.serializer(),reply))
        assertEquals(reply.replyTo,decoded.replyTo)
        assertTrue(exportHistory(VaultState(events = listOf(original,reply)),"peer","self").contains("Ответ на: photo.jpg"))
    }
}
