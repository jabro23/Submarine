package app.submarine.net

import kotlin.test.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class FocusedMailboxExchangeTest {
    @Test fun focusedMailboxRepeatsWhileAnotherMailboxIsStalled() = runBlocking {
        withTimeout(5_000) {
            val focused=Channel<Unit>(Channel.UNLIMITED)
            val stalled=Channel<Unit>(1)
            val release=Channel<Unit>(1)
            val exchange=launch {
                exchangeDiskPeers(listOf("focus","slow","other"),"focus",priorityInterval=10,repeatPriority={ true }) { peer ->
                    if(peer=="focus") focused.send(Unit)
                    if(peer=="slow") { stalled.send(Unit); release.receive() }
                }
            }
            stalled.receive()
            repeat(3) { focused.receive() }
            assertTrue(exchange.isActive)
            release.send(Unit)
            exchange.join()
        }
    }
}
