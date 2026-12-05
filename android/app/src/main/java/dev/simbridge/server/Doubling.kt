package dev.simbridge.server

import kotlin.math.abs
import kotlin.math.roundToInt

/** Quiet sound of more than 16 bit, put into 16 bit without losing what is fine: doubled as often as there is room for it. No Android classes. */
internal object Doubling {
    /** Fills [frame] (16 bit little-endian) and returns how often it was doubled. */
    fun pack(samples: FloatArray, frame: ByteArray): Int {
        var peak = 0f
        for (s in samples) peak = maxOf(peak, abs(s)) // what is not a number stays out
        var times = 0
        var factor = FULL
        while (times < AudioWire.MAX_DOUBLED && peak * (2 shl times) <= ROOM) {
            times++
            factor *= 2
        }
        for (i in 0 until frame.size / 2) {
            val x = samples[i].takeIf { it.isFinite() } ?: 0f
            val sample = (x.coerceIn(-4f, 4f) * factor).roundToInt().coerceIn(-32_768, 32_767)
            frame[2 * i] = sample.toByte()
            frame[2 * i + 1] = (sample shr 8).toByte()
        }
        return times
    }

    private const val FULL = 32_768f
    private const val ROOM = 0.5f
}
