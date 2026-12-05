package dev.simbridge.shell

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** What the probes measure, play and store. Debug builds only: the only place of the app that can write sound to a file. */
internal object ProbeSound {
    private const val SAMPLE_RATE = Pcm.SAMPLE_RATE

    class Stats(val rmsDbfs: Double, val peak: Int)

    fun stats(samples: ShortArray, count: Int): Stats {
        if (count == 0) return Stats(Double.NEGATIVE_INFINITY, 0)
        var sumSq = 0.0
        var peak = 0
        for (i in 0 until count) {
            val s = samples[i].toInt()
            sumSq += s.toDouble() * s
            if (kotlin.math.abs(s) > peak) peak = kotlin.math.abs(s)
        }
        val rms = sqrt(sumSq / count)
        val dbfs = if (rms == 0.0) Double.NEGATIVE_INFINITY else 20 * log10(rms / Short.MAX_VALUE)
        return Stats(dbfs, peak)
    }

    /**
     * `beeps` short beeps (so the listener can tell which variant is playing), a pause,
     * then a steady tone.
     */
    fun signal(beeps: Int, toneSeconds: Double = 3.0): ShortArray {
        val out = ArrayList<Short>()
        repeat(beeps) {
            tone(out, 660.0, 0.15)
            silence(out, 0.20)
        }
        silence(out, 0.40)
        tone(out, 1000.0, toneSeconds)
        return out.toShortArray()
    }

    /** Beeps slow enough to count over a phone line. */
    fun countable(beeps: Int): ShortArray {
        val out = ArrayList<Short>()
        silence(out, 0.5)
        repeat(beeps) {
            tone(out, 800.0, 0.30)
            silence(out, 0.45)
        }
        return out.toShortArray()
    }

    private fun tone(out: MutableList<Short>, hz: Double, seconds: Double) {
        val n = (SAMPLE_RATE * seconds).toInt()
        val fade = SAMPLE_RATE / 100 // 10 ms ramps avoid clicks
        for (i in 0 until n) {
            val env = minOf(1.0, i / fade.toDouble(), (n - i) / fade.toDouble())
            out += (sin(2 * PI * hz * i / SAMPLE_RATE) * env * 0.5 * Short.MAX_VALUE).toInt().toShort()
        }
    }

    private fun silence(out: MutableList<Short>, seconds: Double) {
        repeat((SAMPLE_RATE * seconds).toInt()) { out += 0 }
    }

    fun writeWav(file: File, samples: ShortArray, count: Int) {
        val dataBytes = count * 2
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(0)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + dataBytes); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
                putInt(SAMPLE_RATE); putInt(SAMPLE_RATE * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(dataBytes)
            }
            f.write(header.array())
            val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) body.putShort(samples[i])
            f.write(body.array())
        }
    }
}
