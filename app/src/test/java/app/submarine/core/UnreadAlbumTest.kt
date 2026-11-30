package app.submarine.core

import org.junit.Assert.*
import org.junit.Test

class UnreadAlbumTest {
    @Test fun unreadDoesNotDependOnReadReceiptSettingAndExcludesDeleted() {
        val incoming = Event(chatId = "peer",origin = "peer",text = "hello")
        val state = VaultState(events = listOf(incoming),sendReadReceipts = false)
        assertEquals(1,unreadMessages(state,"peer","self").size)
        assertTrue(unreadMessages(state.copy(seen = setOf(incoming.id)),"peer","self").isEmpty())
        val deleted = incoming.copy(id = newId(),kind = Kind.DELETE,revision = 1)
        assertTrue(unreadMessages(state.copy(events = listOf(incoming,deleted)),"peer","self").isEmpty())
    }
    @Test fun albumsDoNotMergeDifferentAuthorsOrChats() {
        val album = newId()
        fun item(origin: String,chat: String = "peer") = Message(Event(chatId = chat,origin = origin,albumId = album),"",false,false,false,false)
        assertEquals(listOf(2,1,1),messageGroups(listOf(item("self"),item("self"),item("peer"),item("self","other"))).map { it.size })
    }
    @Test fun ordinaryEventsRemainCompatibleWithoutAlbumField() {
        val value = Event(chatId = "peer",origin = "self",text = "hello")
        assertFalse(codec.encodeToString(Event.serializer(),value).contains("albumId"))
    }
}
