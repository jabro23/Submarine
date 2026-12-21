package app.submarine.data

import app.submarine.core.*
import org.junit.Assert.*
import org.junit.Test

class AttachmentVaultPlanTest {
    private val self="self"
    private val peer="peer"
    private val file=Attachment(newId(),"photo.jpg","image/jpeg",12,"a".repeat(64))
    private val event=Event(chatId=peer,origin=self,attachment=file)

    @Test fun pendingOriginalIsProtectedUntilConfirmedDelivery() {
        val pending=VaultState(events=listOf(event),outbox=listOf(event.id))
        val key=VaultAttachment(self,file).key
        assertTrue(key in attachmentVaultPlan(pending,self).protectedKeys)
        val sent=pending.copy(outbox=emptyList(),delivered=setOf(event.id))
        val plan=attachmentVaultPlan(sent,self)
        assertFalse(key in plan.protectedKeys)
        assertTrue(file.sha256 in plan.referencedHashes)
    }

    @Test fun hiddenMessageDoesNotCollectContentStillReferencedElsewhere() {
        val other=event.copy(id=newId(),messageId=newId(),chatId=self,attachment=file.copy(id=newId()))
        val state=VaultState(events=listOf(event,other),delivered=setOf(event.id),hiddenMessages=setOf(event.id))
        val plan=attachmentVaultPlan(state,self)
        assertTrue(file.sha256 in plan.referencedHashes)
        assertTrue(plan.unused.isEmpty())
        val hidden=attachmentVaultPlan(state.copy(hiddenMessages=setOf(event.id,other.id)),self)
        assertFalse(file.sha256 in hidden.referencedHashes)
        assertEquals(2,hidden.unused.size)
    }

    @Test fun pendingGroupLineProtectsItsContent() {
        val line=GroupLine(newId(),self,"Me","",1,file)
        val group=SubGroup(newId(),peer,"Group",setOf(peer,self),lines=listOf(line),pendingLineIds=setOf(line.id))
        val plan=attachmentVaultPlan(VaultState(groups=listOf(group)),self)
        assertTrue(VaultAttachment(self,file).key in plan.protectedKeys)
        assertTrue(VaultAttachment(peer,file).key in plan.protectedKeys)
        assertTrue(file.sha256 in plan.referencedHashes)
    }

    @Test fun emergencyExcludesUnreadAndFavoriteMessages() {
        val now=100*STORAGE_DAY_MS
        val incoming=Event(chatId=peer,origin=peer,attachment=file,timestamp=now-20*STORAGE_DAY_MS)
        val state=VaultState(peers=listOf(Peer(peer,"Peer","")),events=listOf(incoming))
        assertTrue(emergencyAttachmentCandidates(state,self,now).isEmpty())
        val read=state.copy(seen=setOf(incoming.id))
        assertEquals(listOf(incoming),emergencyAttachmentCandidates(read,self,now))
        assertTrue(emergencyAttachmentCandidates(read.copy(chatFavorites=mapOf(peer to listOf(incoming.id))),self,now).isEmpty())
    }
}
