package dev.simbridge.link.audio

import dev.simbridge.link.audio.JitterBuffer.Out
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class JitterBufferTest {
    private val b = JitterBuffer(startFrames = 3, minFrames = 2, maxFrames = 10)
    private fun put(vararg index: Int) = index.forEach { b.put(it.toLong(), byteArrayOf(it.toByte())) }

    /** The number of a frame, -1 concealed, -2 nothing. */
    private fun pull() = when (val o = b.pull()) {
        is Out.Frame -> o.bytes[0].toInt() and 0xff
        Out.Conceal -> -1
        Out.Nothing -> -2
    }

    private fun pull(n: Int) = List(n) { pull() }

    @Test
    fun `begins with 60 ms and keeps between 40 and 250, as audio md says`() {
        val d = JitterBuffer()
        for (i in 0L until 2) d.put(i, byteArrayOf(1))
        assertEquals(Out.Nothing, d.pull())
        d.put(2, byteArrayOf(1))
        assertTrue(d.pull() is Out.Frame)
        for (i in 3L until 40) d.put(i, byteArrayOf(1))
        assertEquals(12, d.stats().held)
        for (i in 40L until 40 + JitterBuffer.CALM * 4) {
            d.put(i, byteArrayOf(1))
            assertTrue(d.pull() is Out.Frame)
        }
        assertEquals(2, d.stats().target)
    }

    @Test
    fun `waits for 60 ms, then plays in order`() {
        assertEquals(-2, pull())
        put(5, 6)
        assertEquals(-2, pull())
        put(7)
        assertEquals(listOf(5, 6, 7), pull(3))
    }

    @Test
    fun `a short gap is concealed, a long one skipped`() {
        put(0, 1, 2)
        assertEquals(0, pull())
        put(4, 5)
        assertEquals(listOf(1, 2, -1, 4, 5), pull(5))
        put(20, 21, 22)
        assertEquals(listOf(-1, -1, 20, 21, 22), pull(5))
    }

    @Test
    fun `running dry conceals, then is silent and fills again`() {
        put(0, 1, 2)
        assertEquals(listOf(0, 1, 2, -1, -1, -2, -2), pull(7))
        put(50, 51)
        assertEquals(-2, pull())
        put(52)
        assertEquals(50, pull())
    }

    @Test
    fun `a pause of the sender does not raise the target, lateness does`() {
        put(0, 1, 2)
        pull(6)
        put(100, 101, 102) // muted meanwhile
        assertEquals(3, b.stats().target)
        pull(6)
        put(103) // late: that moment was already concealed
        assertEquals(4, b.stats().target)
        assertEquals(1, b.stats().late)
        put(104) // the same stall counts once
        assertEquals(4, b.stats().target)
    }

    @Test
    fun `the target stays below 200 ms and comes down to 40 ms`() {
        var i = 0
        repeat(20) {
            repeat(12) { put(i++) }
            var last: Int
            do last = pull() while (last != -2)
            b.put(0, byteArrayOf(0))
        }
        assertEquals(10, b.stats().target)
        i += 100
        repeat(12) { b.put((i++).toLong(), byteArrayOf(1)) }
        repeat(JitterBuffer.CALM * 9) {
            b.put((i++).toLong(), byteArrayOf(1))
            assertEquals(1, pull())
        }
        assertEquals(2, b.stats().target)
    }

    @Test
    fun `a burst after a stall does not become delay`() {
        for (i in 0 until 40) b.put(i.toLong(), byteArrayOf(i.toByte()))
        assertEquals(10, b.stats().held)
        assertEquals(37, pull()) // only the newest 60 ms
        assertEquals(37L, b.stats().dropped)
    }

    @Test
    fun `holding a little too much for 2 s drops one frame`() {
        put(0, 1, 2, 3)
        pull()
        var i = 4
        repeat(2) { b.put((i++).toLong(), byteArrayOf(9)) } // one frame more than the target, after each pull
        fun second() = repeat(50) {
            b.put((i++).toLong(), byteArrayOf(9))
            assertEquals("no hole", true, pull() >= 0)
        }
        assertEquals("the burst at the start", 1L, b.stats().dropped)
        assertEquals(4, b.stats().held)
        second()
        assertEquals(1L, b.stats().dropped)
        second() // the first 2 s began with little in it
        second()
        second()
        assertEquals(2L, b.stats().dropped)
        repeat(10) { second() }
        assertTrue("${b.stats().held}", b.stats().held in 2..3)
    }

    @Test
    fun `two frames or more too much for half a second are gone at once`() {
        for (stall in 2..8) { // 12 is all that it holds
            val d = JitterBuffer()
            var i = 0L
            fun put() = d.put(i++, byteArrayOf(9))
            repeat(3) { put() }
            assertTrue(d.pull() is Out.Frame)
            repeat(stall + 1) { put() } // after a stall of the radio
            assertEquals(3 + stall, d.stats().held)
            fun after(ms: Int) = repeat(ms / 20) {
                put()
                assertTrue("no hole", d.pull() is Out.Frame)
            }
            after(480)
            assertEquals("$stall: not for a moment only", 0L, d.stats().dropped)
            after(520)
            assertEquals(stall.toLong(), d.stats().dropped)
            assertEquals(3, d.stats().held)
            after(5_000)
            assertEquals("what is needed stays", stall.toLong(), d.stats().dropped)
        }
    }

    @Test
    fun `jitter that uses the frames now and then keeps them`() {
        val d = JitterBuffer(startFrames = 3, minFrames = 2, maxFrames = 12)
        var i = 0L
        repeat(6) { d.put(i++, byteArrayOf(9)) }
        for (n in 0 until 500) {
            if (n % 20 < 15) d.put(i++, byteArrayOf(9)) // 5 frames come late, together
            if (n % 20 == 19) repeat(5) { d.put(i++, byteArrayOf(9)) }
            d.pull()
        }
        assertTrue("${d.stats().concealed} ${d.stats().dropped}", d.stats().target >= 4)
        assertTrue("after it has learned, hardly anything is made up: ${d.stats().concealed}", d.stats().concealed < 60)
    }

    @Test
    fun `a frame played or repeated is late`() {
        put(0, 1, 2)
        pull(2)
        put(0, 1)
        assertEquals(2L, b.stats().late)
        assertEquals(2, pull())
    }

    // ------------------------------------------------------------ two ways

    private fun two(index: Int, way: String) = b.put(index.toLong(), byteArrayOf(index.toByte()), way)

    @Test
    fun `the first copy is enough, the second comes with it`() {
        for (i in 0..2) assertTrue(two(i, "a"))
        for (i in 0..2) assertTrue(two(i, "b"))
        assertEquals(3, b.stats().held)
        val out = b.pull() as Out.Frame
        assertEquals(listOf("a", "b"), out.copies.map { it.way })
        assertEquals(3L, b.stats().twice)
        two(1, "a")
        assertEquals("never three", 2, (b.pull() as Out.Frame).copies.size)
        assertEquals(0L, b.stats().late)
    }

    @Test
    fun `an older frame of the slower way fills a hole`() {
        for (i in 0..2) two(i, "a")
        assertEquals(0, pull())
        two(5, "a")
        for (i in listOf(3, 4)) assertTrue(two(i, "b"))
        assertEquals((1..5).toList(), pull(5))
    }

    @Test
    fun `a second copy after its turn is no lateness`() {
        for (i in 0..2) two(i, "a")
        pull(2)
        val target = b.stats().target
        assertEquals(false, two(0, "b"))
        assertEquals(0L, b.stats().late)
        assertEquals(target, b.stats().target)
    }

    /** "b" comes [behind] frames after "a"; then "a" ends. Returns what was made up to wait for it, and after the change. */
    private fun handover(behind: Int, overlap: Int, d: JitterBuffer = JitterBuffer()): Pair<Long, Long> {
        var i = 0
        val tick = { a: Boolean ->
            if (a) d.put(i.toLong(), byteArrayOf(1), "a")
            if (i - behind >= 200) d.put((i - behind).toLong(), byteArrayOf(1), "b")
            i++
            d.pull()
        }
        repeat(200 + behind) { tick(true) }
        repeat(overlap) { tick(true) }
        val before = d.stats()
        repeat(200) { tick(false) }
        return before.stretched to d.stats().concealed - before.concealed
    }

    @Test
    fun `while both come the buffer grows until the slower one is in time, and the change makes no hole`() {
        for (behind in 0..8) {
            val (stretched, holes) = handover(behind, overlap = 80)
            assertEquals("$behind behind, stretched $stretched", 0L, holes)
            assertTrue("no more than needed: $behind, $stretched", stretched <= behind)
        }
        assertTrue("and without it there is one", handover(8, overlap = 0).second > 0)
    }

    @Test
    fun `it is not stretched for a way that is hopeless`() {
        val d = JitterBuffer()
        handover(40, overlap = 100, d)
        assertTrue("${d.stats().held} ${d.stats().target}", d.stats().target <= 12)
    }

    /** Whatever comes on two ways, every index is played at most once, in order, and the buffer stays bounded. */
    @Test
    fun `fuzz two ways`() {
        repeat(300) { seed ->
            val random = Random(seed)
            val d = JitterBuffer()
            val at = longArrayOf(0, 0)
            var last = -1L
            repeat(600) {
                repeat(random.nextInt(4)) {
                    val w = random.nextInt(2)
                    // Each way counts up, with holes, and now and then far.
                    at[w] += 1 + (if (random.nextInt(8) == 0) random.nextLong(if (random.nextInt(50) == 0) 0xffff_0000L else 30L) else 0)
                    at[w] = minOf(at[w], AudioMessage.MAX_INDEX)
                    d.put(at[w], at[w].toString().toByteArray(), w.toString().intern())
                    if (random.nextInt(40) == 0) at[1 - w] = maxOf(at[1 - w], at[w] - random.nextLong(20))
                }
                val out = d.pull()
                if (out is Out.Frame) {
                    val index = String(out.bytes).toLong()
                    assertTrue("seed $seed: $index after $last", index > last)
                    assertTrue(out.copies.size <= 2 && out.copies.all { String(it.bytes).toLong() == index })
                    last = index
                }
                assertTrue(d.stats().held <= 12 && d.stats().target in 2..12)
            }
        }
    }

    /** Arrival times with up to 60 ms of jitter: after the first seconds hardly anything is made up. */
    @Test
    fun `survives jitter`() {
        val random = Random(3)
        var arrival = 0.0
        val arrivals = (0 until 3_000).map { i ->
            arrival = maxOf(arrival, i * 20.0 + random.nextDouble(60.0)) // in order, as on a stream
            arrival
        }
        var next = 0
        var bad = 0
        for (tick in 0 until 3_000) {
            while (next < arrivals.size && arrivals[next] <= tick * 20.0) b.put((next++).toLong(), byteArrayOf(1))
            if (pull() < 0 && tick > 200) bad++
        }
        assertTrue("$bad", bad < 30)
        assertTrue("${b.stats().target}", b.stats().target <= 5)
    }

    @Test
    fun `a faster sender does not fill it up`() {
        var i = 0L
        for (tick in 0 until 20_000) {
            b.put(i++, byteArrayOf(1))
            if (tick % 500 == 0) b.put(i++, byteArrayOf(1)) // 0.2 %
            pull()
        }
        assertTrue("${b.stats().held}", b.stats().held <= b.stats().target + 2)
    }
}
