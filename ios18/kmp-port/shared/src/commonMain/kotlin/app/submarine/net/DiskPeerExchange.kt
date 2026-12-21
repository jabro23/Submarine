package app.submarine.net

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Peers overlap, but each mailbox is processed by one coroutine per direction. */
internal suspend fun <T> exchangeDiskPeers(
    peers:List<T>,priority:T?=null,priorityInterval:Long=ACTIVE_DISK_POLL_MS,
    repeatPriority:()->Boolean={ false },exchange:suspend (T)->Unit
) = coroutineScope {
    if(priority==null || priority !in peers || peers.size<2) {
        val workers=Semaphore(2)
        for(peer in peers) launch { workers.withPermit { exchange(peer) } }
        return@coroutineScope
    }
    // The open chat has one independent worker while all other contacts share the second.
    val background=launch { peers.filterNot { it==priority }.forEach { exchange(it) } }
    exchange(priority)
    while(background.isActive && repeatPriority()) {
        val finished=withTimeoutOrNull(priorityInterval) { background.join(); true } ?: false
        if(finished || !repeatPriority()) break
        exchange(priority)
    }
}

internal const val ACTIVE_DISK_POLL_MS = 1_500L

internal fun diskIdlePollLimit(visible: Boolean, backgroundPollSeconds: Int): Long =
    if (visible) ACTIVE_DISK_POLL_MS else backgroundPollSeconds.coerceIn(10, 60) * 1_000L
