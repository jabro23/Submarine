package app.submarine

import app.submarine.core.Event
import app.submarine.core.Kind
import app.submarine.net.canUseInternetMessages
import app.submarine.net.urgentDiskText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DiskQueuePriorityTest {
    @Test fun reauthenticationNoticeRequiresAnUnsentMessage() {
        val message=app.submarine.core.Event(chatId="peer",origin="me",text="queued")
        val ownNote=app.submarine.core.Event(chatId="me",origin="me",text="note")
        val control=app.submarine.core.Event(chatId="peer",origin="me",kind=app.submarine.core.Kind.GROUP,
            text="""{"op":"meshRoster"}""")
        val events=listOf(message,ownNote,control)
        val state=app.submarine.core.VaultState(diskUrl="configured",events=events,outbox=events.map { it.id })
        org.junit.Assert.assertTrue(state.hasUnsentDiskMessages(emptySet(),"me"))
        org.junit.Assert.assertFalse(state.hasUnsentDiskMessages(setOf(message.id),"me"))
        org.junit.Assert.assertFalse(state.copy(diskUrl="").hasUnsentDiskMessages(emptySet(),"me"))
    }

    @Test fun recentPersonalMessageGetsSlotDuringOldGroupBacklog() {
        val now=1_000_000L
        val old=List(12) {
            Event(chatId="peer",origin="self",kind=Kind.GROUP,timestamp=1_000L+it,
                text="{\"op\":\"line\"}")
        }
        val personal=Event(chatId="peer",origin="self",kind=Kind.MESSAGE,timestamp=now-100_000L)
        val recentGroup=old.first().copy(timestamp=now)
        assertEquals(personal,urgentDiskText(old+personal+recentGroup,now))
        val inviteNotice=personal.copy(text="Приглашение в группу · Test\nsubmarine://group/01234567-89ab-cdef-0123-456789abcdef")
        assertEquals(personal,urgentDiskText(old+personal+inviteNotice,now))
        assertNull(urgentDiskText(old+inviteNotice,now))
        assertFalse(inviteNotice.canUseInternetMessages())
        assertNull(urgentDiskText(old,now))
        assertNull(urgentDiskText(listOf(personal,recentGroup),now))
    }
}
