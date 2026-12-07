package app.submarine.net

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Peers overlap, but each mailbox is processed by one coroutine per direction. */
internal suspend fun <T> exchangeDiskPeers(peers: List<T>, exchange: suspend (T) -> Unit) = coroutineScope {
    val workers = Semaphore(2)
    for (peer in peers) launch { workers.withPermit { exchange(peer) } }
}

internal const val ACTIVE_DISK_POLL_MS = 1_500L

internal fun diskIdlePollLimit(visible: Boolean, backgroundPollSeconds: Int): Long =
    if (visible) ACTIVE_DISK_POLL_MS else backgroundPollSeconds.coerceIn(10, 60) * 1_000L
