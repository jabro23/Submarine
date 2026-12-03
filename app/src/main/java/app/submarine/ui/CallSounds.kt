package app.submarine.ui

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.*
import kotlin.math.*

/** Quiet generated signals, no media files or network requests. */
suspend fun playCallCue(connected: Boolean? = null) = withContext(Dispatchers.IO) {
    val rate = 16000
    val duration = if(connected == null) 0.18 else 0.34
    val samples = ShortArray((rate*duration).toInt()) { i ->
        val t = i.toDouble()/rate
        val first = when(connected) { true -> 520.0; false -> 760.0; null -> 430.0 }
        val sweep = when(connected) { true -> 950.0; false -> -1000.0; null -> 100.0 }
        val envelope = min(1.0,t/0.015)*exp(-7*t)*min(1.0,(duration-t)/0.03)
        (sin(2*PI*(first*t+sweep*t*t/2))*envelope*if(connected == null) 1800 else 3200).toInt().toShort()
    }
    var player: AudioTrack? = null
    try {
        player = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(samples.size*2).setTransferMode(AudioTrack.MODE_STATIC).build()
        player.write(samples,0,samples.size); player.play(); delay((duration*1000).toLong()+80)
    } catch(e: CancellationException) { throw e } catch(_: Exception) { /* An optional cue must never interrupt a call. */ }
    finally { player?.let { runCatching { it.stop() }; it.release() } }
}
