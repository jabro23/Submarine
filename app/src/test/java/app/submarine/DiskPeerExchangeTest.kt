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
    @Test fun recentIncompletePacketsRetryQuicklyButBackOff() {
        assertEquals(listOf(1000L,2000L,4000L,8000L,15000L,15000L),
            (1..6).map { app.submarine.net.recentPacketRetryMs(it) })
    }

    @Test fun animateFreshInsertionsButNotOpeningOrPrependingHistory() {
        val before=listOf("a","c")
        val after=listOf("older","a","b","c","d")
        assertEquals(setOf("b","d"),app.submarine.ui.addedHistoryKeys(before,after))
        assertTrue(app.submarine.ui.addedHistoryKeys(before,before).isEmpty())
        assertTrue(app.submarine.ui.addedHistoryKeys(before,listOf("older")+before).isEmpty())
    }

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
    @Test fun directHandshakeGetsAReservedSlotDuringMessageBurst() {
        val call="call-0-fixture.bin"
        val texts=(1..10).map { "text-$it.bin" }
        val signal=app.submarine.net.INTERNET_SIGNAL_FILE
        val proof=app.submarine.net.INTERNET_PROOF_FILE
        val ordered=listOf(call)+texts+listOf(proof,signal)
        assertEquals(listOf(call,texts[0],signal,proof,texts[1],texts[2]),
            app.submarine.net.prioritizedDiskReceiveBatch(ordered,6))
        assertEquals(texts.take(6),app.submarine.net.prioritizedDiskReceiveBatch(texts,6))
    }
    @Test fun pushEnrollmentReplyIsReadDuringMessageBurst() {
        val call="call-0-fixture.bin"
        val texts=(1..10).map { "text-$it.bin" }
        val signal=app.submarine.net.INTERNET_SIGNAL_FILE
        val proof=app.submarine.net.INTERNET_PROOF_FILE
        val reply=app.submarine.push.PAIR_REPLY_FILE
        val metadata=app.submarine.push.pairingMetadataFile(reply,"a".repeat(32))
        val ordered=listOf(call)+texts+listOf(proof,signal,reply,metadata)
        assertEquals(reply,app.submarine.push.pairingFileKind(metadata))
        assertEquals(listOf(call,texts[0],signal,proof,reply,metadata),
            app.submarine.net.prioritizedDiskReceiveBatch(ordered,6))
    }
    @Test fun alternativeRouteAddressIsReadDuringWebRtcHandshake() {
        val call="call-0-fixture.bin"
        val texts=(1..10).map { "text-$it.bin" }
        val signal=app.submarine.net.INTERNET_SIGNAL_FILE
        val proof=app.submarine.net.INTERNET_PROOF_FILE
        val ygg=app.submarine.net.YGG_CAPABILITY_FILE
        val ordered=listOf(call)+texts+listOf(ygg,proof,signal)
        assertEquals(listOf(call,texts[0],signal,proof,ygg,texts[1]),
            app.submarine.net.prioritizedDiskReceiveBatch(ordered,6))
    }
    @Test fun backgroundPollingBacksOffEvenInFastMode() {
        assertEquals(1_500L, diskIdlePollLimit(true, 60))
        assertEquals(10_000L, diskIdlePollLimit(false, 2))
        assertEquals(15_000L, diskIdlePollLimit(false, 15))
        assertEquals(60_000L, diskIdlePollLimit(false, 60))
    }
}
