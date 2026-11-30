package app.submarine

import app.submarine.core.*
import org.junit.Assert.*
import org.junit.Test

class AlbumSavingTest {
    @Test fun selectionExcludesOtherAuthorsChatsDeletedAndNonPhotos() {
        val album = newId()
        fun photo(origin: String = "self",chat: String = "friend",mime: String = "image/jpeg") = Event(chatId = chat,origin = origin,albumId = album,attachment = Attachment(newId(),"file",mime,1,"hash"))
        val first = photo(); val second = photo(); val removed = photo(); val hidden = photo()
        val events = listOf(first,second,removed,hidden,photo("other"),photo(chat = "elsewhere"),photo(mime = "image/gif"),photo(mime = "application/pdf"),Event(chatId = "friend",origin = "self",messageId = removed.messageId,kind = Kind.DELETE))
        val state = VaultState(events = events,hiddenMessages = setOf(hidden.id))
        val selected = messages(state,"friend","self").first { it.base.id == first.id }
        assertEquals(setOf(first.id,second.id),albumPhotosForSaving(state,selected,"self").map { it.base.id }.toSet())
    }
}
