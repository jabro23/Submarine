package app.submarine.data

internal const val SHORT_GIF_REPEAT_COUNT = 2
private const val LONG_GIF_CENTISECONDS = 500

// Inspect the frame delays without decoding or copying the compressed image data.
internal fun gifRepeatCount(bytes: ByteArray): Int {
    fun byteAt(index: Int) = bytes[index].toInt() and 0xff
    fun colorTableSize(flags: Int) = if (flags and 0x80 == 0) 0 else 3 * (2 shl (flags and 7))
    fun skipBlocks(start: Int): Int {
        var index = start
        while (index < bytes.size) {
            val length = byteAt(index++)
            if (length == 0) return index
            if (length > bytes.size - index) break
            index += length
        }
        return bytes.size
    }

    if (bytes.size < 13) return SHORT_GIF_REPEAT_COUNT
    val header = bytes.decodeToString(0, 6)
    if (header != "GIF87a" && header != "GIF89a") return SHORT_GIF_REPEAT_COUNT
    var index = 13 + colorTableSize(byteAt(10))
    var duration = 0
    var delay = 0
    while (index < bytes.size) {
        when (byteAt(index++)) {
            0x21 -> {
                if (index >= bytes.size) break
                val label = byteAt(index++)
                if (label == 0xf9 && index <= bytes.size - 6 && byteAt(index) == 4) {
                    delay = byteAt(index + 2) or (byteAt(index + 3) shl 8)
                }
                if (label == 0x01) delay = 0
                index = skipBlocks(index)
            }
            0x2c -> {
                if (index > bytes.size - 9) break
                val data = index + 9 + colorTableSize(byteAt(index + 8))
                if (data >= bytes.size) break
                index = skipBlocks(data + 1)
                duration += if (delay >= 2) delay else 10
                if (duration >= LONG_GIF_CENTISECONDS) return 0
                delay = 0
            }
            else -> break
        }
    }
    return SHORT_GIF_REPEAT_COUNT
}
