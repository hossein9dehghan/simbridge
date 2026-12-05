package dev.simbridge.link.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundMeterTest {
    private var now = 100L
    private val lines = ArrayList<String>()
    private val meter = SoundMeter("x", { now }) { lines += it }

    @Test
    fun `one line every 5 s, counted anew`() {
        meter.count("lost", 0)
        meter.beat("gap")
        now += 60
        meter.beat("gap")
        now += 20
        meter.beat("gap")
        meter.count("cap", 3)
        meter.count("cap")
        meter.max("queue", 2)
        meter.max("queue", 1)
        meter.show("via", "L2CAP")
        meter.tick()
        assertTrue(lines.isEmpty())
        now += 5_000
        meter.tick()
        meter.tick()
        assertEquals("x ms=5080 lost=0 cap=4 gap=60 queue=2 via=L2CAP", lines.single())
        meter.beat("gap") // the gap across two lines counts in the second
        now += 5_000
        meter.tick()
        assertEquals("x ms=5000 lost=0 cap=0 gap=5000 via=L2CAP", lines.last())
    }

    @Test
    fun `what counts by itself is told as a difference`() {
        meter.total("late", 5)
        meter.total("late", 7)
        meter.total("late", 1) // began anew
        now += 5_000
        meter.tick()
        assertEquals("x ms=5000 late=7", lines.single())
    }
}
