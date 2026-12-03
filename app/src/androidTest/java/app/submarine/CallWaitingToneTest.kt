package app.submarine

import android.media.MediaPlayer
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.CallWaitingTone
import org.junit.Assert.*
import org.junit.Test

class CallWaitingToneTest {
    @Test fun repeatedStartsLoopAndStopOnVoiceChannel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val tone = CallWaitingTone(instrumentation.targetContext)
        val field = CallWaitingTone::class.java.getDeclaredField("player").apply { isAccessible = true }
        try {
            repeat(3) {
                instrumentation.runOnMainSync { tone.start() }
                var playing = false
                var duration = 0
                val deadline = SystemClock.elapsedRealtime() + 5000
                while (!playing && SystemClock.elapsedRealtime() < deadline) {
                    instrumentation.runOnMainSync {
                        val player = field.get(tone) as? MediaPlayer
                        playing = player?.isPlaying == true
                        if (playing) {
                            assertTrue(player!!.isLooping)
                            duration = player.duration
                        }
                    }
                    if (!playing) SystemClock.sleep(50)
                }
                assertTrue("Waiting sound must start on every attempt", playing)
                assertTrue(duration > 0)
                SystemClock.sleep(duration.toLong() * 2 + 250)
                instrumentation.runOnMainSync {
                    assertTrue("Playback must survive two complete repeats", (field.get(tone) as MediaPlayer).isPlaying)
                    tone.stop()
                    assertNull(field.get(tone))
                    tone.start(); tone.stop() // Cancellation while preparing must not restart playback.
                }
                SystemClock.sleep(200)
                instrumentation.runOnMainSync { assertNull(field.get(tone)) }
            }
        } finally {
            instrumentation.runOnMainSync { tone.stop() }
        }
    }
}
