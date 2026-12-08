package app.submarine

import app.submarine.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class PendingIncomingTest {
    @Test fun onlyAnActualMessageFromTheExpectedAuthorConfirmsTheHint() {
        val scope=CoroutineScope(SupervisorJob())
        try {
            val hints=PendingIncomingMessages(scope)
            val self="self"
            val author="signed-contact"
            val state=VaultState(peers=listOf(Peer(author,"Contact","localhost")))
            val id=newId()
            val second=newId()
            assertFalse(hints.expect(state,self,author,id,"different-author"))
            assertTrue(hints.expect(state,self,author,id,author))
            assertTrue(hints.expect(state,self,author,second,author))
            assertFalse(hints.expect(state,self,author,id,author))
            val message=Event(id=id,chatId=author,origin=author,text="Actual message")
            hints.received(state.copy(events=listOf(message.copy(kind=Kind.READ))))
            assertFalse(hints.items.value.first().confirmed)
            hints.received(state.copy(events=listOf(message)))
            assertTrue(hints.items.value.first { it.id==id }.confirmed)
            assertFalse(hints.items.value.first { it.id==second }.confirmed)
            assertFalse(hints.expect(state.copy(events=listOf(message)),self,author,id,author))
        } finally {
            scope.cancel()
        }
    }
}
