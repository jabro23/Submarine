package app.submarine.net

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import app.submarine.R
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SonarLoop(val startMs: Long, val durationMs: Int)

/** Owned by the call, so changing screens does not interrupt the waiting tone. */
internal class CallWaitingTone(private val context: Context) {
    private var player: MediaPlayer? = null
    private val timing = MutableStateFlow<SonarLoop?>(null)
    val loop = timing.asStateFlow()

    fun start() {
        if (player != null) return
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            context.resources.openRawResourceFd(R.raw.sonar_waiting).use {
                next.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            next.setVolume(0.18f, 0.18f)
            next.isLooping = true
            next.setOnPreparedListener { ready ->
                if (player === ready) runCatching {
                    ready.start()
                    if (ready.duration > 0) timing.value = SonarLoop(SystemClock.elapsedRealtime() - ready.currentPosition, ready.duration)
                }.onFailure { stop() }
            }
            next.setOnErrorListener { failed, _, _ -> if (player === failed) stop(); true }
            next.prepareAsync()
        } catch (_: Exception) {
            stop() // A sound failure must not terminate the voice call.
        }
    }

    fun stop() {
        timing.value = null
        val previous = player ?: return
        player = null
        previous.setOnPreparedListener(null)
        previous.setOnErrorListener(null)
        previous.release()
    }
}
