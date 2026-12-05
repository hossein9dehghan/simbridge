package dev.simbridge.link.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import java.util.Random

class LevelerTest {
    private val random = Random(7)
    private var n = 0

    /** Like speech: a voice of 140 Hz with formants, syllables of about 200 ms with dips, words, pauses; plus noise. Peak and noise in dBFS. */
    private fun speech(peakDb: Double, noiseDb: Double = -85.0, talks: (Double) -> Boolean = { it % 3.0 < 2.2 }): DoubleArray {
        val peak = 10.0.pow(peakDb / 20)
        val noise = 10.0.pow(noiseDb / 20)
        return DoubleArray(320) {
            val t = n++ / 16_000.0
            val syllable = abs(sin(PI * t / 0.22)).pow(0.7)
            var voice = 0.0
            if (talks(t)) for ((h, a) in listOf(1 to .35, 2 to .25, 4 to .2, 5 to .25, 11 to .12, 17 to .08)) voice += a * sin(2 * PI * 140 * h * t + h)
            peak * syllable * voice.coerceIn(-1.0, 1.0) + noise * random.nextGaussian()
        }
    }

    private fun pcm(x: DoubleArray, doubled: Int = 0) = ByteArray(640).also { out ->
        x.forEachIndexed { i, v ->
            val s = (v * 32_768 * (1 shl doubled)).roundToInt().coerceIn(-32_768, 32_767)
            out[2 * i] = s.toByte()
            out[2 * i + 1] = (s shr 8).toByte()
        }
    }

    private fun samples(frame: ByteArray) = IntArray(320) { (frame[2 * it].toInt() and 0xff) or (frame[2 * it + 1].toInt() shl 8) }
    private fun db(x: Double) = if (x <= 0) -120.0 else 20 * log10(x / 32_768)
    private fun peak(frame: ByteArray) = db(samples(frame).maxOf { abs(it) }.toDouble())

    /** The loudest of each second. */
    private fun run(l: Leveler, seconds: Int, doubled: Int = 0, make: () -> DoubleArray): List<Double> =
        List(seconds) { (1..50).maxOf { peak(l.apply(pcm(make(), doubled), doubled)) } }

    @Test fun quietSpeechComesToOneLoudness() {
        for (level in listOf(-20.0, -33.0, -42.0, -46.0)) {
            n = 0
            val l = Leveler()
            val out = run(l, 20) { speech(level) }
            assertTrue("$level: $out", out.drop(8).filter { it > -30 }.all { it in -10.0..-2.0 })
        }
        // More than 42 dB away: as loud as it goes.
        n = 0
        val out = run(Leveler(), 20) { speech(-52.0) }
        assertTrue("$out", out.drop(10).max() in -14.0..-8.0)
    }

    @Test fun loudSpeechIsLeftAlone() {
        val l = Leveler()
        val out = run(l, 10) { speech(-6.0) }
        assertTrue("$out", out.drop(1).max() in -9.0..-3.0)
        assertTrue("${l.gainDb}", l.gainDb < 4)
    }

    /** The phone forgets that it is silent: +40 dB from one frame to the next. */
    @Test fun aSuddenJumpNeverClips() {
        for (jump in listOf(-9.0, -3.0, 0.0)) {
            n = 0
            val l = Leveler()
            run(l, 12) { speech(-49.0) { true } }
            assertTrue("${l.gainDb}", l.gainDb > 38)
            val first = l.apply(pcm(speech(jump) { true }))
            assertTrue("inside the first frame: ${peak(first)}", peak(first) <= -0.5)
            assertTrue("no square wave", samples(first).count { abs(it) > 32_000 } < 16)
            val out = run(l, 1) { speech(jump) { true } }
            assertTrue("$out", out.single() <= -0.5)
            assertTrue("${l.gainDb}", l.gainDb < 10)
            // And back: not at once, but in a few seconds.
            run(l, 1) { speech(-49.0) { true } }
            assertTrue("${l.gainDb}", l.gainDb < 25)
            run(l, 5) { speech(-49.0) { true } }
            assertTrue("${l.gainDb}", l.gainDb > 33)
        }
    }

    /** The silence is made again every 2 s: for 100 ms the call is captured much louder. */
    @Test fun aMomentDoesNotLowerTheVoice() {
        for (moment in listOf(-9.0, -20.0, -28.0)) for (frames in listOf(3, 5, 8)) {
            n = 0
            val l = Leveler()
            run(l, 12) { speech(-46.0) { true } }
            val out = ArrayList<Double>()
            repeat(500) { f ->
                val isMoment = f % 100 < frames
                val frame = l.apply(pcm(speech(if (isMoment) moment else -46.0) { true }))
                assertTrue("$moment", peak(frame) <= -0.5)
                if (!isMoment) out += peak(frame)
            }
            // The loudest of every quarter of a second.
            val voice = out.chunked(12).map { it.max() }.sorted()
            assertTrue("$moment, $frames: $voice", voice[voice.size / 2] > -10 && voice[voice.size / 10] > -14)
        }
    }

    @Test fun noiseDoesNotSwellUp() {
        for (noise in listOf(-90.0, -70.0, -60.0, -50.0)) {
            n = 0
            val l = Leveler()
            run(l, 30) { speech(-120.0, noise) { false } }
            assertEquals("$noise", 0.0, l.gainDb, 0.5)
            // Begun with what the last call needed: not more than noise deserves.
            val remembered = Leveler(42.0)
            run(remembered, 30) { speech(-120.0, noise) { false } }
            assertTrue("$noise: ${remembered.gainDb}", remembered.gainDb <= Leveler.NOISE_MOST_DB + 0.1)
        }
    }

    @Test fun betweenWordsTheNoiseStaysWhereItIs() {
        val l = Leveler()
        run(l, 12) { speech(-45.0, -80.0) { true } }
        val before = l.gainDb
        repeat(90) {
            l.apply(pcm(speech(-45.0, -80.0) { false }))
            assertTrue("never louder in a pause", l.gainDb <= before + 1e-9)
        }
        assertEquals("a pause of 1.8 s", before, l.gainDb, 0.01)
        run(l, 5) { speech(-45.0, -80.0) { false } }
        assertTrue(l.gainDb <= Leveler.NOISE_MOST_DB + 0.1)
    }

    /** As captured on the test phone on 2026-11-25: noise at -80 dBFS, quiet speech. It is not heard between the words, and the words are whole. */
    @Test fun noHissBetweenWords() {
        val l = Leveler(30.0)
        run(l, 12) { speech(-42.0, -80.0) }
        val pause = List(100) { l.apply(pcm(speech(-42.0, -80.0) { false })) }.drop(60).map { rms(it) }
        assertTrue("$pause", pause.all { it < -60 })
        // The first syllable after it is as loud as the later ones.
        val words = List(50) { peak(l.apply(pcm(speech(-42.0, -80.0) { true }))) }
        assertTrue("$words", words.take(13).max() > -14 && words.max() > -12)
    }

    private fun rms(frame: ByteArray) = db(kotlin.math.sqrt(samples(frame).sumOf { it.toDouble() * it } / 320))

    @Test fun silenceStaysSilence() {
        val l = Leveler(42.0)
        repeat(1_000) { assertTrue(l.apply(ByteArray(640)).all { b -> b == 0.toByte() }) }
        assertTrue(!l.hasHeard)
    }

    /** What was remembered: the first word of the next call is loud already. */
    @Test fun beginsWhereTheLastCallEnded() {
        val l = Leveler()
        run(l, 15) { speech(-46.0) }
        assertTrue(l.hasHeard)
        n = 0
        val next = Leveler(l.speechDb)
        val out = run(next, 1) { speech(-46.0) }
        assertTrue("$out", out.single() > -14)
    }

    @Test fun whatWasDoubledIsTheSameSound() {
        n = 0
        val a = run(Leveler(), 10) { speech(-46.0) }
        n = 0
        val b = run(Leveler(), 10, doubled = 5) { speech(-46.0) }
        a.zip(b).forEach { (x, y) -> assertEquals(x, y, 1.5) }
        // Off: as it was captured.
        n = 0
        val off = Leveler(20.0).apply { on = false }
        val frame = pcm(speech(-40.0))
        assertSame(frame, off.apply(frame))
        assertTrue(abs(samples(off.apply(pcm(DoubleArray(320) { 0.001 }, 5), 5))[7] - 33) <= 1)
    }

    /** 16 bit at -60 dBFS is 5 bits of sound; with the doubling the gain brings no more noise than there was. */
    @Test fun doublingKeepsTheResolution() {
        fun noiseAfter(doubled: Int): Double {
            val l = Leveler(42.0)
            var error = 0.0
            repeat(60) { f ->
                // A voice, not the noise of a pause.
                val x = DoubleArray(320) { (if (f < 30) 0.00004 else 0.0008) * sin(2 * PI * 440 * (f * 320 + it) / 16_000) }
                val out = samples(l.apply(pcm(x, doubled), doubled))
                if (f < 50) return@repeat
                val gain = x.indices.sumOf { x[it] * out[it] } / x.sumOf { it * it } / 32_768
                for (i in x.indices) (out[i] / 32_768.0 / gain - x[i]).let { error += it * it }
            }
            return 10 * log10(error / (10 * 320))
        }
        val plain = noiseAfter(0)
        val fine = noiseAfter(7)
        assertTrue("$plain $fine", fine < plain - 25)
    }
}
