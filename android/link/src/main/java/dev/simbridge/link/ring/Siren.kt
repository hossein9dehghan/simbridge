package dev.simbridge.link.ring

import kotlin.math.PI
import kotlin.math.sin

/** The sound of a phone that wants to be found: our own, where small loudspeakers and ears are loudest. 16 bit, mono. */
internal object Siren {
    const val RATE = 44_100
    private const val NOTE_MS = 180
    private val NOTES = intArrayOf(2_400, 3_000, 2_400, 3_000, 0)

    /** One round, to be repeated without a gap. */
    fun round(): ShortArray {
        val note = RATE * NOTE_MS / 1_000
        val fade = RATE / 200
        val out = ShortArray(note * NOTES.size)
        NOTES.forEachIndexed { n, hz ->
            if (hz == 0) return@forEachIndexed
            for (i in 0 until note) {
                val edge = minOf(i, note - 1 - i, fade) / fade.toDouble() // no clicks
                val wave = sin(2 * PI * hz * i / RATE)
                out[n * note + i] = (edge * wave * Short.MAX_VALUE * 0.95).toInt().toShort()
            }
        }
        return out
    }
}
