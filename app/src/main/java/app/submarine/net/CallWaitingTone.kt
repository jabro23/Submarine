package app.submarine.net

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import app.submarine.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class SonarLoop(
    val mediaTimeUs:Long,val systemTimeNanos:Long,val clockRate:Float,val durationMs:Int
) {
    fun positionMs(nowNanos:Long):Float {
        val elapsedUs=(nowNanos-systemTimeNanos).coerceAtLeast(0L)*clockRate/1_000.0
        val position=(mediaTimeUs+elapsedUs)/1_000.0
        return (position % durationMs).toFloat().coerceAtLeast(0f)
    }
}

/** Owned by the call, so changing screens does not interrupt the waiting tone. */
internal class CallWaitingTone(private val context: Context) {
    private var player: MediaPlayer? = null
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var sampling:Job?=null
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
                    val duration=ready.duration
                    if(duration>0) sampling=scope.launch {
                        while(player===ready) {
                            val clock=runCatching {
                                ready.timestamp?.takeIf { android.os.Build.VERSION.SDK_INT>=29 }?.let { SonarLoop(it.anchorMediaTimeUs,it.anchorSystemNanoTime,it.mediaClockRate,duration) }
                                    ?: SonarLoop(ready.currentPosition.toLong()*1_000,System.nanoTime(),if(ready.isPlaying) 1f else 0f,duration)
                            }.getOrNull()
                            if(clock!=null) timing.value=clock
                            delay(100)
                        }
                    }
                }.onFailure { stop() }
            }
            next.setOnErrorListener { failed, _, _ -> if (player === failed) stop(); true }
            next.prepareAsync()
        } catch (_: Exception) {
            stop() // A sound failure must not terminate the voice call.
        }
    }

    fun stop() {
        sampling?.cancel()
        sampling=null
        timing.value = null
        val previous = player ?: return
        player = null
        previous.setOnPreparedListener(null)
        previous.setOnErrorListener(null)
        previous.release()
    }
}
