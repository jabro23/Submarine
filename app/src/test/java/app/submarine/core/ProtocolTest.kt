package app.submarine.core

import org.junit.Assert.*
import org.junit.Test
import java.io.*

class ProtocolTest {
    private val self = "alice"
    private val peer = "bob"
    private fun base() = Event(chatId = peer,origin = self,text = "original")
    @Test fun foreignAuthorCannotEditOrDeleteOurMessage() {
        val original = base()
        val attack = original.copy(id = newId(),origin = peer,kind = Kind.EDIT,revision = 50,text = "forged")
        val deletion = attack.copy(id = newId(),kind = Kind.DELETE)
        val result = messages(VaultState(events = listOf(original,attack,deletion)),peer,self).single()
        assertEquals("original",result.text); assertFalse(result.deleted)
    }
    @Test fun tombstoneWinsOverDelayedEditsAndCreationOrder() {
        val original = base()
        val deletion = original.copy(id = newId(),kind = Kind.DELETE,revision = 2)
        val edit = original.copy(id = newId(),kind = Kind.EDIT,revision = 10,text = "late")
        assertTrue(messages(VaultState(events = listOf(deletion,edit,original)),peer,self).single().deleted)
    }
    @Test fun editOrderUsesRevisionNotClockOrArrival() {
        val original = base()
        val old = original.copy(id = newId(),kind = Kind.EDIT,revision = 1,text = "old",timestamp = Long.MAX_VALUE)
        val new = old.copy(id = newId(),revision = 2,text = "new",timestamp = 1)
        assertEquals("new",messages(VaultState(events = listOf(original,new,old)),peer,self).single().text)
    }
    @Test fun readReceiptMustMatchRecipientAndMessageAuthor() {
        val original = base()
        val receipt = Event(chatId = peer,origin = "mallory",messageId = original.messageId,kind = Kind.READ,targetAuthor = self)
        assertFalse(messages(VaultState(events = listOf(original,receipt)),peer,self).single().read)
        assertTrue(messages(VaultState(events = listOf(original,receipt.copy(origin = peer))),peer,self).single().read)
        assertFalse(messages(VaultState(events = listOf(original,receipt.copy(origin = peer,targetAuthor = "wrong"))),peer,self).single().read)
    }
    @Test fun sameMessageIdFromDifferentAuthorsDoesNotMerge() {
        val original = base()
        val remote = original.copy(id = newId(),origin = peer,text = "separate")
        assertEquals(2,messages(VaultState(events = listOf(original,remote)),peer,self).size)
    }
    @Test fun duplicateMessageDoesNotRenderTwice() {
        val original = base()
        assertEquals(1,messages(VaultState(events = listOf(original,original)),peer,self).size)
    }
    @Test fun acknowledgmentsAreNotReadReceipts() {
        val original = base()
        val message = messages(VaultState(events = listOf(original),delivered = setOf(original.id)),peer,self).single()
        assertTrue(message.delivered); assertFalse(message.read)
    }
    @Test fun framingSupportsMultilineUnicode() {
        val bytes = ByteArrayOutputStream(); val text = "Привет 🌊\nстрока 2"
        writeFrame(DataOutputStream(bytes),text)
        assertEquals(text,readFrame(DataInputStream(ByteArrayInputStream(bytes.toByteArray()))))
    }
    @Test fun oversizedFrameRejectedBeforeAllocation() {
        for(size in listOf(-1,0,MAX_FRAME+1,Int.MAX_VALUE)) {
            val bytes = ByteArrayOutputStream(); DataOutputStream(bytes).writeInt(size)
            assertThrows(IllegalArgumentException::class.java) { readFrame(DataInputStream(ByteArrayInputStream(bytes.toByteArray()))) }
        }
    }
    @Test fun truncatedFrameRejected() {
        val bytes = ByteArrayOutputStream(); DataOutputStream(bytes).apply { writeInt(50); write(byteArrayOf(1,2)) }
        assertThrows(EOFException::class.java) { readFrame(DataInputStream(ByteArrayInputStream(bytes.toByteArray()))) }
    }
    @Test fun invalidAttachmentAndOversizedTextRejected() {
        assertThrows(IllegalArgumentException::class.java) { validateEvent(base().copy(text = "x".repeat(16_001))) }
        assertThrows(IllegalArgumentException::class.java) { validateEvent(base().copy(attachment = Attachment("../escape","file","image/gif",1,"0".repeat(64)))) }
        assertThrows(IllegalArgumentException::class.java) { validateEvent(base().copy(attachment = Attachment(newId(),"file","image/gif",MAX_ATTACHMENT+1,"0".repeat(64)))) }
        assertThrows(IllegalArgumentException::class.java) { validateEvent(base().copy(kind = Kind.EDIT,attachment = Attachment(newId(),"file","image/gif",1,"0".repeat(64)))) }
    }
}
