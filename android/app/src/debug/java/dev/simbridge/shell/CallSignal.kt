package dev.simbridge.shell

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Numbers about call audio: a known noise signal, levels, and how much of one signal is in another.
 * No Android classes, so it runs in JVM tests.
 */
internal object CallSignal {
    const val RATE = 16_000
    const val BLOCK = 320 // 20 ms
    const val SILENCE_DB = -120.0

    fun db(rms: Double): Double = if (rms <= 0.0) SILENCE_DB else (20 * log10(rms / Short.MAX_VALUE)).coerceAtLeast(SILENCE_DB)

    fun rms(x: ShortArray, from: Int, to: Int): Double {
        if (to <= from) return 0.0
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (to - from))
    }

    /** Noise in the telephone band with a speech-like envelope, so that a phone's noise reduction passes some of it. */
    fun noise(samples: Int, seed: Long, dbfs: Double = -26.0): ShortArray {
        val random = java.util.Random(seed)
        val x = DoubleArray(samples) { random.nextGaussian() }
        val low = exp(-2 * PI * 3_000.0 / RATE)
        val high = exp(-2 * PI * 350.0 / RATE)
        repeat(2) { onePole(x, low) }
        repeat(2) { // high pass: what is left after removing the slow part
            val slow = x.copyOf()
            onePole(slow, high)
            for (i in x.indices) x[i] -= slow[i]
        }
        val step = RATE / 8
        var from = 1.0
        var to = 1.0
        for (i in x.indices) {
            if (i % step == 0) {
                from = to
                to = 0.25 + 0.75 * random.nextDouble()
            }
            x[i] *= from + (to - from) * (i % step) / step
        }
        val rms = sqrt(x.sumOf { it * it } / samples.coerceAtLeast(1))
        if (rms == 0.0) return ShortArray(samples)
        val gain = Math.pow(10.0, dbfs / 20) * Short.MAX_VALUE / rms
        return ShortArray(samples) { (x[it] * gain).coerceIn(-32_000.0, 32_000.0).toInt().toShort() }
    }

    private fun onePole(x: DoubleArray, a: Double) {
        var y = 0.0
        for (i in x.indices) {
            y = a * y + (1 - a) * x[i]
            x[i] = y
        }
    }
}

/** Levels of one capture. [quiet] and [loud] are the 10th and 90th percentile of the 20 ms levels, in dBFS. */
internal class Levels(
    val samples: Int,
    val rms: Double,
    val quiet: Double,
    val loud: Double,
    val peak: Int,
    val clipped: Int,
    /** Share of 20 ms blocks that are exactly zero. */
    val zeroShare: Double,
    /** Runs of 5 ms or more of exact zeros with signal on both sides: dropouts, or gaps in the far codec. */
    val holes: Int,
) {
    val empty get() = samples == 0 || zeroShare > 0.99

    companion object {
        fun of(x: ShortArray, count: Int = x.size): Levels {
            val blocks = count / CallSignal.BLOCK
            val db = DoubleArray(blocks) { CallSignal.db(CallSignal.rms(x, it * CallSignal.BLOCK, (it + 1) * CallSignal.BLOCK)) }
            var peak = 0
            var clipped = 0
            var run = 0
            var holes = 0
            var seenSignal = false
            for (i in 0 until count) {
                val v = abs(x[i].toInt())
                if (v > peak) peak = v
                if (v >= 32_700) clipped++
                if (v == 0) run++
                else {
                    if (seenSignal && run >= CallSignal.RATE / 200) holes++
                    run = 0
                    seenSignal = true
                }
            }
            val zero = (0 until blocks).count { db[it] <= CallSignal.SILENCE_DB }
            db.sort()
            fun at(p: Double) = if (blocks == 0) CallSignal.SILENCE_DB else db[((blocks - 1) * p).toInt()]
            return Levels(count, CallSignal.db(CallSignal.rms(x, 0, count)), at(0.1), at(0.9), peak, clipped,
                if (blocks == 0) 1.0 else zero.toDouble() / blocks, holes)
        }
    }
}

/**
 * Whether a reference signal is inside a capture. The capture is cut into half-second blocks, each block is
 * compared at every delay, and the results are added for the same delay. [control] is the same with the
 * reference played backwards: what chance alone gives.
 */
internal class Match(val value: Double, val control: Double, val lagMs: Double, val gainDb: Double, val blocks: Int) {
    /** Clearly more than chance. */
    val found get() = blocks >= MIN_BLOCKS && value >= 0.10 && value >= 2.5 * control
    val absent get() = blocks >= MIN_BLOCKS && value < 0.10 && value < 4 * control

    companion object {
        const val MIN_BLOCKS = 3
        private const val LEN = CallSignal.RATE / 2
        private const val SIZE = 32_768
        private const val MAX_BLOCKS = 24
        const val MAX_LAG = SIZE - LEN - 1

        /** [capture] sample 0 belongs to [ref] sample [refOffset]; delays from -[lead] to [maxLag] - [lead] samples are tried. */
        fun of(ref: ShortArray, refOffset: Int, capture: ShortArray, count: Int = capture.size, maxLag: Int = 16_000, lead: Int = 0): Match {
            require(maxLag in 1..MAX_LAG)
            val real = scan(ref, refOffset + lead, capture, count, maxLag, backwards = false)
            val control = scan(ref, refOffset + lead, capture, count, maxLag, backwards = true)
            return Match(real.best, control.best, (real.lag - lead) * 1000.0 / CallSignal.RATE,
                if (real.gain <= 0.0) CallSignal.SILENCE_DB else 20 * log10(real.gain), real.blocks)
        }

        private class Scan(val best: Double, val lag: Int, val gain: Double, val blocks: Int)

        private fun scan(ref: ShortArray, refOffset: Int, cap: ShortArray, count: Int, maxLag: Int, backwards: Boolean): Scan {
            val total = DoubleArray(maxLag + 1)
            val gainSum = DoubleArray(maxLag + 1)
            var blocks = 0
            var at = 0
            while (blocks < MAX_BLOCKS && at + LEN + maxLag <= count) {
                val r = refOffset + at
                if (r >= 0 && r + LEN <= ref.size && CallSignal.db(CallSignal.rms(ref, r, r + LEN)) > -65) {
                    add(ref, r, cap, at, maxLag, backwards, total, gainSum)
                    blocks++
                }
                at += LEN / 2
            }
            if (blocks == 0) return Scan(0.0, 0, 0.0, 0)
            var lag = 0
            for (i in total.indices) if (abs(total[i]) > abs(total[lag])) lag = i
            return Scan(abs(total[lag]) / blocks, lag, abs(gainSum[lag]) / blocks, blocks)
        }

        private fun add(
            ref: ShortArray, r: Int, cap: ShortArray, at: Int, maxLag: Int, backwards: Boolean, total: DoubleArray, gainSum: DoubleArray,
        ) {
            val len = LEN + maxLag
            val ar = DoubleArray(SIZE)
            val ai = DoubleArray(SIZE)
            var refEnergy = 0.0
            for (i in 0 until LEN) {
                val v = ref[if (backwards) r + LEN - 1 - i else r + i].toDouble()
                ar[i] = v
                refEnergy += v * v
            }
            val br = DoubleArray(SIZE)
            val bi = DoubleArray(SIZE)
            val energy = DoubleArray(len + 1)
            for (i in 0 until len) {
                val v = cap[at + i].toDouble()
                br[i] = v
                energy[i + 1] = energy[i] + v * v
            }
            Fft.run(ar, ai)
            Fft.run(br, bi)
            // conj(A) * B, then the inverse transform written as a forward one of the conjugate.
            for (i in 0 until SIZE) {
                val re = ar[i] * br[i] + ai[i] * bi[i]
                val im = ar[i] * bi[i] - ai[i] * br[i]
                ar[i] = re
                ai[i] = -im
            }
            Fft.run(ar, ai)
            for (lag in 0..maxLag) {
                val sum = ar[lag] / SIZE
                val e = energy[lag + LEN] - energy[lag]
                if (e > LEN) total[lag] += sum / sqrt(refEnergy * e) // quieter than 1 step: nothing there
                gainSum[lag] += sum / refEnergy
            }
        }
    }
}

/** In-place radix-2 transform; the length is a power of two. */
internal object Fft {
    fun run(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2
            val c = DoubleArray(half) { cos(-2 * PI * it / len) }
            val s = DoubleArray(half) { sin(-2 * PI * it / len) }
            for (start in 0 until n step len) {
                for (k in 0 until half) {
                    val p = start + k
                    val q = p + half
                    val tr = re[q] * c[k] - im[q] * s[k]
                    val ti = re[q] * s[k] + im[q] * c[k]
                    re[q] = re[p] - tr
                    im[q] = im[p] - ti
                    re[p] += tr
                    im[p] += ti
                }
            }
            len *= 2
        }
    }
}
