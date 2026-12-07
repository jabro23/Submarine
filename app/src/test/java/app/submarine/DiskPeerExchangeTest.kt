package app.submarine

import app.submarine.net.diskIdlePollLimit
import app.submarine.net.exchangeDiskPeers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DiskPeerExchangeTest {
    @Test fun stalledMailboxDoesNotBlockAnotherDialogInEitherDirection() = runBlocking {
        withTimeout(5_000) {
            val entered = Channel<Pair<String, Int>>(Channel.UNLIMITED)
            val release = List(3) { Channel<Unit>(Channel.UNLIMITED) }
            val directions = listOf("send", "receive").map { direction ->
                launch {
                    exchangeDiskPeers(listOf(0, 1, 2)) { peer ->
                        entered.send(direction to peer)
                        release[peer].receive()
                    }
                }
            }
            assertEquals(
                setOf("send" to 0, "send" to 1, "receive" to 0, "receive" to 1),
                List(4) { entered.receive() }.toSet()
            )
            assertTrue(entered.tryReceive().isFailure)
            repeat(2) { release[1].send(Unit) }
            assertEquals(setOf("send" to 2, "receive" to 2), List(2) { entered.receive() }.toSet())
            repeat(2) {
                release[0].send(Unit)
                release[2].send(Unit)
            }
            directions.forEach { it.join() }
        }
    }

    @Test fun backgroundPollingBacksOffEvenInFastMode() {
        assertEquals(1_500L, diskIdlePollLimit(true, 60))
        assertEquals(10_000L, diskIdlePollLimit(false, 2))
        assertEquals(15_000L, diskIdlePollLimit(false, 15))
        assertEquals(60_000L, diskIdlePollLimit(false, 60))
    }
}
