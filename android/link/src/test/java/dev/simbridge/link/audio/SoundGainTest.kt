package dev.simbridge.link.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundGainTest {
    private fun pcm(vararg samples: Int) = ByteArray(samples.size * 2) { i -> (samples[i / 2] shr (8 * (i % 2))).toByte() }
    private fun samples(frame: ByteArray) = List(frame.size / 2) { (frame[2 * it].toInt() and 0xff) or (frame[2 * it + 1].toInt() shl 8) }
    private fun gain(db: Int, vararg samples: Int) = samples(SoundGain().apply { this.db = db }.apply(pcm(*samples)))

    @Test
    fun `at 0 dB a frame is not touched`() {
        val frame = pcm(1, -32_768, 32_767)
        assertSame(frame, SoundGain().apply(frame))
        val g = SoundGain().apply { db = 6 }
        assertNotSame(frame, g.apply(frame))
        g.db = 0
        assertSame(frame, g.apply(frame))
        assertEquals("the frame itself is never changed", listOf(1, -32_768, 32_767), samples(frame))
    }

    @Test
    fun `quiet sound is only made larger`() {
        assertEquals(listOf(0, 1_995, -1_995, 3_991), gain(6, 0, 1_000, -1_000, 2_000))
        assertEquals(listOf(3_981), gain(12, 1_000))
        assertEquals(listOf(501, -501), gain(-6, 1_000, -1_000))
    }

    @Test
    fun `loud sound bends, keeps its order and its sign, and never leaves the range`() {
        for (db in listOf(1, 3, 6, 9, 12, 18)) {
            val all = (-32_768..32_767 step 7).toList().toIntArray()
            val out = gain(db, *all)
            assertTrue(out.all { it in -32_767..32_767 })
            for (i in 1 until out.size) assertTrue("$db dB at ${all[i]}", out[i] >= out[i - 1])
            for (i in out.indices) assertTrue(out[i] == 0 || (out[i] > 0) == (all[i] > 0))
            assertTrue("no step where it begins to bend", (1 until out.size).all { out[it] - out[it - 1] <= 7 * 8 + 1 })
        }
        assertEquals("the same up and down", gain(9, 12_345).single(), -gain(9, -12_345).single())
    }

    @Test
    fun `a wrong value cannot hurt ears`() {
        assertEquals(18, SoundGain().apply { db = 60 }.db)
        assertEquals(-12, SoundGain().apply { db = -99 }.db)
    }

    @Test
    fun `the loudest sample of a frame`() {
        assertEquals(-120, SoundGain.peakDb(pcm(0, 0)))
        assertEquals(0, SoundGain.peakDb(pcm(0, -32_768)))
        assertEquals(0, SoundGain.peakDb(pcm(32_767)))
        assertEquals(-6, SoundGain.peakDb(pcm(1, 16_384, -100)))
        assertEquals(-90, SoundGain.peakDb(pcm(1)))
        assertEquals(6, SoundGain.peakDb(SoundGain().apply { db = 6 }.apply(pcm(3_000))) - SoundGain.peakDb(pcm(3_000)))
    }
}
