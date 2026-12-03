package app.submarine.core

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class TransportCodecTest {
    @Test fun acceptsOptionalFieldsInPacketsRepliesAndNestedEvents() {
        val packet = transportCodec.decodeFromString<Packet>(
            """{"name":"Peer","status":"","newField":true,"event":{"chatId":"chat","origin":"peer","newDetail":1}}"""
        )
        assertEquals("chat", packet.event?.chatId)
        assertEquals("Peer", transportCodec.decodeFromString<Reply>(
            """{"name":"Peer","status":"","optional":true}"""
        ).name)
        assertEquals(packet, codec.decodeFromString<Packet>(codec.encodeToString(packet)))
    }

    @Test fun requiredFieldsTypesAndStrictStorageStillMatter() {
        assertTrue(runCatching { transportCodec.decodeFromString<Packet>("""{"status":"","extra":true}""") }.isFailure)
        assertTrue(runCatching { transportCodec.decodeFromString<Reply>("""{"name":7,"status":""}""") }.isFailure)
        assertTrue(runCatching { codec.decodeFromString<VaultState>("""{"extra":true}""") }.isFailure)
    }
}
