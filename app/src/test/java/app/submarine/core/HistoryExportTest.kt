package app.submarine.core

import org.junit.Assert.*
import org.junit.Test

class HistoryExportTest {
    @Test fun exportUsesCurrentTextAndOmitsHiddenAndDeletedContent() {
        val first = Event(chatId = "peer",origin = "self",text = "old")
        val hidden = Event(chatId = "peer",origin = "peer",text = "hidden secret")
        val deleted = Event(chatId = "peer",origin = "self",text = "deleted secret")
        val state = VaultState(events = listOf(first,hidden,deleted,
            first.copy(id = newId(),kind = Kind.EDIT,revision = 1,text = "Новый текст 🌊"),
            deleted.copy(id = newId(),kind = Kind.DELETE,revision = 1,text = "")),hiddenMessages = setOf(hidden.id))
        val restored = codec.decodeFromString<VaultState>(codec.encodeToString(VaultState.serializer(),state))
        val text = exportHistory(restored,"peer","self")
        assertTrue(text.contains("Новый текст 🌊"))
        assertFalse(text.contains("old"))
        assertFalse(text.contains("hidden secret"))
        assertFalse(text.contains("deleted secret"))
        assertTrue(text.contains("Сообщение удалено"))
        assertEquals(2,messages(restored,"peer","self").size)
    }
    @Test fun fifteenMegabyteAttachmentFitsWireEnvelope() {
        val file = Attachment(newId(),"photo.jpg","image/jpeg",15*1024*1024,"a".repeat(64))
        validateEvent(Event(chatId = "peer",origin = "self",attachment = file))
        assertTrue((file.size.toLong()+2)/3*4+100_000 < MAX_FRAME)
        assertThrows(IllegalArgumentException::class.java) {
            validateEvent(Event(chatId = "peer",origin = "self",attachment = file.copy(size = file.size+1)))
        }
    }
}
