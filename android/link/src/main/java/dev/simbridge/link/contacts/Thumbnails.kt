package dev.simbridge.link.contacts

/** Which photos may be sent (`sync.md`). Reads the JPEG's headers only: no pixel is decoded. */
internal object Thumbnails {
    const val MAX_SIDE = 96
    const val MAX_BYTES = 6 * 1024

    fun fits(jpeg: ByteArray): Boolean {
        if (jpeg.size > MAX_BYTES) return false
        val (width, height) = size(jpeg) ?: return false
        return width in 1..MAX_SIDE && height in 1..MAX_SIDE
    }

    /** Width and height, or null if it is not a JPEG. */
    fun size(data: ByteArray): Pair<Int, Int>? {
        fun at(i: Int) = data[i].toInt() and 0xFF
        fun two(i: Int) = (at(i) shl 8) or at(i + 1)
        if (data.size < 4 || two(0) != 0xFFD8) return null
        var i = 2
        while (i + 4 <= data.size) {
            if (at(i) != 0xFF) return null
            val marker = at(i + 1)
            when {
                marker == 0xFF -> i++ // a fill byte
                marker == 0x01 || marker in 0xD0..0xD7 -> i += 2
                // SOF0 to SOF15 except DHT, JPG and DAC, which share the range.
                marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC ->
                    return if (i + 9 <= data.size) two(i + 7) to two(i + 5) else null
                marker == 0xD9 || marker == 0xDA -> return null // the picture begins without a size
                else -> i += 2 + two(i + 2) // a wrong length ends at something that is no marker
            }
        }
        return null
    }
}
