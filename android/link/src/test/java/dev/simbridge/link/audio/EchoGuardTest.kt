package dev.simbridge.link.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

class EchoGuardTest {
    private val random = Random(3)

    /** Levels like those of speech: words with dips and pauses. */
    private inner class Voice(private val peak: Double, private val talks: (Int) -> Boolean) {
        private var left = 0
        private var level = -90.0
        fun at(frame: Int): Double {
            if (!talks(frame)) return -80.0 + random.nextGaussian()
            if (left-- <= 0) {
                left = 4 + random.nextInt(10)
                level = if (random.nextInt(4) == 0) -70.0 else peak - random.nextInt(14)
            }
            return level + 2 * random.nextGaussian()
        }
    }

    private fun sum(a: Double, b: Double) = 10 * log10(10.0.pow(a / 10) + 10.0.pow(b / 10))

    private class Heard(val echo: Boolean, val own: Double, val other: Double, val back: Double)

    private fun run(seconds: Int, way: Int, loss: Double, own: Voice, other: Voice, guard: EchoGuard = EchoGuard(), jitter: Boolean = true): List<Heard> {
        val said = ArrayList<Double>()
        return List(seconds * 50) { f ->
            said += own.at(f)
            // Two at a time, as the pump does.
            if (!jitter || f % 2 == 1) { if (jitter) guard.up(said[f - 1]); guard.up(said[f]) }
            val back = if (f >= way) said[f - way] - loss + 2 * random.nextGaussian() else -90.0
            val o = other.at(f)
            Heard(guard.down(sum(sum(back, o), -62.0)), said[f], o, back)
        }
    }

    @Test fun whatComesBackIsFound() {
        for (way in listOf(6, 15, 32, 60)) for (loss in listOf(12.0, 26.0, 34.0)) {
            val guard = EchoGuard()
            val all = run(30, way, loss, Voice(-6.0) { it % 400 < 250 }, Voice(-20.0) { it % 400 in 280..380 }, guard)
            assertTrue("$way: ${guard.lag}", abs(guard.lag!! - way) <= 3)
            assertEquals("$way", loss, guard.lossDb, 9.0)
            val later = all.drop(10 * 50)
            val echoes = later.filter { it.back > -50 && it.other < it.back - 15 }
            assertTrue("$way $loss: ${echoes.count { it.echo }} of ${echoes.size}", echoes.count { it.echo } > 0.8 * echoes.size)
            val words = later.filter { it.other > -40 && it.back < -55 }
            assertTrue("$way $loss: ${words.count { it.echo }} of ${words.size}", words.count { it.echo } < 0.1 * words.size)
        }
    }

    @Test fun whoSpeaksLouderThanTheEchoIsHeard() {
        val all = run(40, 20, 30.0, Voice(-6.0) { it % 300 < 200 }, Voice(-8.0) { it % 500 > 300 }).drop(15 * 50)
        val both = all.filter { it.other > it.back + 14 && it.other > -30 }
        assertTrue("${both.count { it.echo }} of ${both.size}", both.count { it.echo } < 0.15 * both.size)
    }

    @Test fun aConversationWithoutEchoIsLeftAlone() {
        repeat(8) {
            // They take turns, and the answer comes a little after.
            val all = run(60, 0, 200.0, Voice(-6.0) { it % 500 < 220 }, Voice(-15.0) { it % 500 in 250..480 })
            assertTrue("${all.count { it.echo }}", all.count { it.echo } < 0.02 * all.size)
        }
    }

    /** The other side turned its loudspeaker off. */
    @Test fun itIsForgottenWhenNothingComesBack() {
        val guard = EchoGuard()
        run(20, 20, 26.0, Voice(-6.0) { it % 300 < 200 }, Voice(-20.0) { false }, guard, jitter = false)
        assertTrue(guard.lag != null)
        run(20, 0, 200.0, Voice(-6.0) { it % 300 < 200 }, Voice(-20.0) { false }, guard, jitter = false)
        assertNull(guard.lag)
    }

    @Test fun silenceTellsNothing() {
        val guard = EchoGuard()
        val all = run(20, 10, 20.0, Voice(-6.0) { false }, Voice(-20.0) { it % 200 < 100 }, guard)
        assertNull(guard.lag)
        assertTrue(all.none { it.echo })
    }

    /** Never from one frame to the next: that crackles. */
    @Test fun itComesAndGoesSoftly() {
        val guard = EchoGuard()
        var last = 0.0
        val voice = Voice(-6.0) { it % 300 < 200 }
        val said = List(2_000) { voice.at(it) }
        for (f in said.indices) {
            guard.up(said[f])
            guard.down(if (f >= 20) said[f - 20] - 10 else -70.0)
            assertTrue(abs(guard.duckDb - last) <= 4.0)
            last = guard.duckDb
        }
        assertTrue(guard.lag != null)
    }

    @Test fun anEchoIsNotMadeLoud() {
        val l = Leveler(40.0)
        val frame = ByteArray(640)
        repeat(20) { f ->
            for (i in 0 until 320) {
                val s = (330 * kotlin.math.sin(i * 0.3)).toInt() // -40 dBFS
                frame[2 * i] = s.toByte()
                frame[2 * i + 1] = (s shr 8).toByte()
            }
            val out = SoundGain.peakDb(l.apply(frame, duckDb = 24.0))
            if (f > 1) assertTrue("$out", out <= -22)
        }
        assertEquals(40.0, l.gainDb, 0.1)
        assertTrue(max(0.0, l.gainDb) > 0)
    }
}
