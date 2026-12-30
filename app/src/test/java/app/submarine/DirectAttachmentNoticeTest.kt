package app.submarine

import app.submarine.core.Attachment
import app.submarine.core.Event
import app.submarine.core.Packet
import app.submarine.core.codec
import app.submarine.net.isLargeDirectAttachmentFrame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectAttachmentNoticeTest {
    @Test fun onlyLargeAttachmentBodiesQualify() {
        val attachment = Attachment("file", "video.mp4", "video/mp4", 2 * 1024 * 1024, "hash")
        val event = Event(chatId = "chat", origin = "peer", attachment = attachment)
        val body = "A".repeat((attachment.size + 2) / 3 * 4)
        val packet = Packet(name = "Contact", status = "", event = event, data = body)

        assertTrue(isLarge(packet))
        val photo=attachment.copy(name="photo.jpg",mime="image/jpeg")
        assertTrue(isLarge(packet.copy(event=event.copy(attachment=photo))))
        assertFalse(isLarge(packet.copy(event=event.copy(attachment=photo,albumId="album"))))
        assertFalse(isLarge(packet.copy(event = event.copy(attachment = null))))
        assertFalse(isLarge(packet.copy(event = event.copy(attachment = attachment.copy(size = 1024)))))
        assertFalse(isLarge(packet.copy(data = null)))
        val encoded=codec.encodeToString(Packet.serializer(),packet).encodeToByteArray()
        assertFalse(isLargeDirectAttachmentFrame(encoded,minOf(encoded.size,48*1024)) { it==event.id })
    }

    private fun isLarge(packet: Packet): Boolean {
        val bytes = codec.encodeToString(Packet.serializer(), packet).encodeToByteArray()
        return isLargeDirectAttachmentFrame(bytes, minOf(bytes.size, 48 * 1024))
    }
}
