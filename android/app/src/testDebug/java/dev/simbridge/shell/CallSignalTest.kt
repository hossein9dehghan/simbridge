package dev.simbridge.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

class CallSignalTest {
    private val rate = CallSignal.RATE
    private val ref = CallSignal.noise(rate * 8, 1)

    private fun hiss(n: Int, rms: Double, seed: Long) = Random(seed).let { r -> ShortArray(n) { (r.nextGaussian() * rms).toInt().toShort() } }

    /** [ref] from [from], [delay] samples late, times [gain], plus noise. */
    private fun heard(seconds: Double, from: Int, delay: Int, gain: Double, noise: ShortArray) = ShortArray((seconds * rate).toInt()) {
        val i = from + it - delay
        ((if (i in ref.indices) ref[i] * gain else 0.0) + noise[it]).toInt().toShort()
    }

    @Test fun fourierTransformMatchesTheDefinition() {
        val r = Random(5)
        val x = DoubleArray(16) { r.nextDouble() }
        val y = DoubleArray(16) { r.nextDouble() }
        val re = x.copyOf()
        val im = y.copyOf()
        Fft.run(re, im)
        for (k in 0 until 16) {
            var a = 0.0
            var b = 0.0
            for (n in 0 until 16) {
                val w = -2 * PI * k * n / 16
                a += x[n] * Math.cos(w) - y[n] * sin(w)
                b += x[n] * sin(w) + y[n] * Math.cos(w)
            }
            assertEquals(a, re[k], 1e-9)
            assertEquals(b, im[k], 1e-9)
        }
    }

    @Test fun noiseIsRepeatableAndAtItsLevel() {
        assertTrue(ref.contentEquals(CallSignal.noise(rate * 8, 1)))
        assertFalse(ref.contentEquals(CallSignal.noise(rate * 8, 2)))
        assertEquals(-26.0, Levels.of(ref).rms, 0.5)
        assertEquals(0, Levels.of(ref).clipped)
    }

    @Test fun findsALeakWithItsDelayAndGain() {
        for ((gain, delay) in listOf(1.0 to 0, 0.1 to 640, 0.01 to 5_000, -0.1 to 12_345)) {
            val cap = heard(2.7, rate, delay, gain, hiss(rate * 3, 3.0, 9))
            val m = Match.of(ref, rate, cap)
            assertTrue("gain $gain delay $delay: ${m.value} ${m.control}", m.found)
            assertEquals(delay * 1000.0 / rate, m.lagMs, 0.1)
            assertEquals(20 * Math.log10(Math.abs(gain)), m.gainDb, 1.5)
        }
    }

    @Test fun findsALeakUnderSpeechLikeSound() {
        val other = CallSignal.noise(rate * 13, 77)
        val m = Match.of(ref, 0, heard(7.0, 0, 800, 0.3, other))
        assertTrue("${m.value} ${m.control}", m.found)
    }

    @Test fun sayNothingWhenNothingIsThere() {
        for ((name, cap) in listOf(
            "hiss" to hiss(rate * 3, 30.0, 3),
            "other noise" to CallSignal.noise(rate * 3, 99),
            "tone" to ShortArray(rate * 3) { (8_000 * sin(2 * PI * 440 * it / rate)).toInt().toShort() },
        )) {
            val m = Match.of(ref, 0, cap)
            assertFalse("$name ${m.value} ${m.control}", m.found)
        }
        assertTrue(Match.of(ref, 0, hiss(rate * 3, 30.0, 3)).absent)
        assertEquals(0.0, Match.of(ref, 0, ShortArray(rate * 3)).value, 0.0)
    }

    @Test fun aLeadFindsTheOtherOrder() {
        val cap = heard(3.0, rate, -1_000, 0.5, hiss(rate * 3, 3.0, 4))
        val m = Match.of(ref, rate, cap, lead = 3_200)
        assertTrue(m.found)
        assertEquals(-62.5, m.lagMs, 0.1)
    }

    @Test fun tooShortOrOutsideTheReferenceIsNeitherFoundNorAbsent() {
        for (m in listOf(Match.of(ref, 0, hiss(rate, 30.0, 3)), Match.of(ref, 100_000_000, hiss(rate * 3, 30.0, 3)), Match.of(ref, -100_000_000, hiss(rate * 3, 30.0, 3)))) {
            assertEquals(0, m.blocks)
            assertFalse(m.found)
            assertFalse(m.absent)
        }
    }

    @Test fun levels() {
        val silent = Levels.of(ShortArray(rate))
        assertTrue(silent.empty)
        assertEquals(CallSignal.SILENCE_DB, silent.rms, 0.0)
        val full = Levels.of(ShortArray(rate) { if (it % 2 == 0) 32_767 else -32_767 })
        assertEquals(0.0, full.rms, 0.01)
        assertEquals(rate, full.clipped)
        // A quarter of a second of sound, then half a second of zeros, then sound: one hole, quiet and loud differ.
        val gap = ShortArray(rate) { if (it in 4_000 until 12_000) 0 else if (it % 2 == 0) 1_000 else -1_000 }
        val l = Levels.of(gap)
        assertEquals(1, l.holes)
        assertEquals(0.5, l.zeroShare, 0.03)
        assertEquals(CallSignal.SILENCE_DB, l.quiet, 0.0)
        assertEquals(-30.3, l.loud, 0.1)
        assertTrue(Levels.of(ShortArray(0)).empty)
    }
}
