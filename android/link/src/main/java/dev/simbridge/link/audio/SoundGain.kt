package dev.simbridge.link.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Makes PCM (16 bit little-endian) louder or quieter. Below [KNEE] of full scale it is a plain factor; above, it bends softly towards full
 * scale and never reaches beyond it, so loud words get rounder instead of crackling. It has no memory, so it adds no delay
 * and cannot pump. At 0 dB a frame passes as it is.
 */
class SoundGain {
    var db = 0
        set(value) {
            field = value.coerceIn(LOWEST_DB, HIGHEST_DB)
            factor = 10.0.pow(field / 20.0)
        }
    private var factor = 1.0

    /** [frame] itself at 0 dB, otherwise a new one. */
    fun apply(frame: ByteArray): ByteArray {
        if (db == 0) return frame
        val out = ByteArray(frame.size)
        for (i in 0 until frame.size / 2) {
            val sample = bend(sample(frame, i) * factor)
            out[2 * i] = sample.toByte()
            out[2 * i + 1] = (sample shr 8).toByte()
        }
        return out
    }

    private fun bend(x: Double): Int {
        val size = abs(x) / FULL
        if (size <= KNEE) return x.roundToInt()
        val bent = (KNEE + (1 - KNEE) * tanh((size - KNEE) / (1 - KNEE))) * FULL
        return (if (x < 0) -bent else bent).roundToInt()
    }

    companion object {
        const val LOWEST_DB = -12
        const val HIGHEST_DB = 18

        /** -4.4 dBFS. */
        private const val KNEE = 0.6
        private const val FULL = 32_767.0
        const val SILENCE_DB = -120

        private fun sample(frame: ByteArray, i: Int): Int = (frame[2 * i].toInt() and 0xff) or (frame[2 * i + 1].toInt() shl 8)

        /** The loudest sample, in dB below full scale, rounded. */
        fun peakDb(frame: ByteArray): Int {
            var peak = 0
            for (i in 0 until frame.size / 2) peak = maxOf(peak, abs(sample(frame, i)))
            return if (peak == 0) SILENCE_DB else (20 * log10(peak / 32_768.0)).roundToInt()
        }
    }
}
