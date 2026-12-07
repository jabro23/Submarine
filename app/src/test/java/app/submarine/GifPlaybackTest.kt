package app.submarine

import app.submarine.data.gifRepeatCount
import org.junit.Assert.assertEquals
import org.junit.Test

class GifPlaybackTest {
    @Test fun durationAcrossFramesDeterminesRepeatCount() {
        assertEquals(2, gifRepeatCount(gif(249, 250)))
        assertEquals(0, gifRepeatCount(gif(250, 250)))
        assertEquals(0, gifRepeatCount(gif(10, 620)))
        assertEquals(2, gifRepeatCount("GIF89a".encodeToByteArray()))
    }

    private fun gif(vararg delays: Int): ByteArray {
        val header = "GIF89a".encodeToByteArray() + byteArrayOf(1, 0, 1, 0, 0, 0, 0)
        val blocks = delays.flatMap { delay ->
            val control = byteArrayOf(0x21, 0xf9.toByte(), 4, 0, delay.toByte(), (delay shr 8).toByte(), 0, 0)
            val image = byteArrayOf(0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 1, 0x44, 0)
            (control + image).asIterable()
        }
        return header + blocks.toByteArray() + 0x3b.toByte()
    }
}
