package dev.simbridge.protocol.link

import dev.simbridge.protocol.link.LinkException.Reason
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

class FragmentsTest {
    private fun message(n: Int) = ByteArray(n) { it.toByte() }

    private fun reassembler(max: Int = 1024, firstSeq: Int = 0) = Reassembler(firstSeq) { max }

    /** header, optional declared total, payload */
    private fun frag(flags: Int, seq: Int, total: Long? = null, payload: Int = 0, fill: Int = 0x55): ByteArray {
        val length = total?.let { t -> ByteArray(4) { (t ushr (24 - 8 * it)).toByte() } } ?: ByteArray(0)
        return byteArrayOf((flags or seq).toByte()) + length + ByteArray(payload) { fill.toByte() }
    }

    @Test
    fun `layout of single and multi fragment messages`() {
        // 15 bytes fill a 20-byte fragment exactly: one fragment, FIRST|LAST.
        val one = Fragmenter().split(message(15), 20)
        assertArrayEquals(byteArrayOf(0xC0.toByte(), 0, 0, 0, 15) + message(15), one.single())
        val two = Fragmenter().split(message(16), 20)
        assertEquals(2, two.size)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0, 0, 0, 16) + message(15), two[0])
        assertArrayEquals(byteArrayOf(0x41, 15), two[1])
    }

    @Test
    fun `every fragment but the last is full and none exceeds the limit`() {
        for (n in listOf(1, 14, 15, 16, 33, 34, 35, 165, 600, 5000)) for (limit in listOf(20, 21, 182, 244, 512)) {
            val parts = Fragmenter().split(message(n), limit)
            for (p in parts.dropLast(1)) assertEquals(limit, p.size)
            assertTrue(parts.last().size in 2..limit)
            assertEquals(1, parts.count { it[0].toInt() and 0x80 != 0 })
            assertEquals(1, parts.count { it[0].toInt() and 0x40 != 0 })
        }
    }

    @Test
    fun `round trip over many messages with sequence wrap and changing limits`() {
        val f = Fragmenter()
        val r = reassembler(1 shl 20)
        val rnd = Random(1)
        var count = 0
        repeat(300) {
            val m = ByteArray(1 + rnd.nextInt(3000)).also(rnd::nextBytes)
            val parts = f.split(m, 20 + rnd.nextInt(493))
            for (p in parts.dropLast(1)) assertNull(r.add(p))
            for (p in parts) assertEquals(count++ and 63, p[0].toInt() and 63)
            assertArrayEquals(m, r.add(parts.last()))
        }
        assertTrue(count > 200)
    }

    @Test
    fun `sender refuses empty messages and tiny limits`() {
        assertThrows(IllegalArgumentException::class.java) { Fragmenter().split(ByteArray(0), 20) }
        assertThrows(IllegalArgumentException::class.java) { Fragmenter().split(message(1), 19) }
        assertThrows(IllegalArgumentException::class.java) { Fragmenter(64) }
    }

    @Test
    fun `rejects a wrong sequence number`() {
        assertLinkFails(Reason.FRAGMENT_BAD_SEQ) { reassembler().add(frag(0xC0, 1, 3, 3)) }
        val repeated = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_BAD_SEQ) { repeated.add(frag(0x40, 0, payload = 5)) }
        val skipped = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_BAD_SEQ) { skipped.add(frag(0x40, 2, payload = 5)) }
        // The sequence continues across messages.
        val next = reassembler().apply { add(frag(0xC0, 0, 3, 3)) }
        assertLinkFails(Reason.FRAGMENT_BAD_SEQ) { next.add(frag(0xC0, 0, 3, 3)) }
        // 63 is followed by 0.
        val wrap = reassembler(firstSeq = 63).apply { add(frag(0xC0, 63, 3, 3)) }
        assertArrayEquals(ByteArray(3) { 0x55 }, wrap.add(frag(0xC0, 0, 3, 3)))
    }

    @Test
    fun `rejects FIRST inside a message`() {
        val r = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_UNEXPECTED_FIRST) { r.add(frag(0x80, 1, 10, 5)) }
    }

    @Test
    fun `rejects a continuation without FIRST`() {
        assertLinkFails(Reason.FRAGMENT_MISSING_FIRST) { reassembler().add(frag(0, 0, payload = 5)) }
        val after = reassembler().apply { add(frag(0xC0, 0, 3, 3)) }
        assertLinkFails(Reason.FRAGMENT_MISSING_FIRST) { after.add(frag(0x40, 1, payload = 1)) }
    }

    @Test
    fun `rejects an empty payload`() {
        assertLinkFails(Reason.FRAGMENT_EMPTY) { reassembler().add(frag(0x80, 0, 10)) }
        assertLinkFails(Reason.FRAGMENT_EMPTY) { reassembler().add(frag(0xC0, 0, 10)) }
        val r = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_EMPTY) { r.add(frag(0, 1)) }
    }

    @Test
    fun `rejects fragments shorter than their header`() {
        assertLinkFails(Reason.FRAGMENT_TOO_SHORT) { reassembler().add(ByteArray(0)) }
        for (n in 1..4) assertLinkFails(Reason.FRAGMENT_TOO_SHORT) { reassembler().add(ByteArray(n).also { it[0] = 0x80.toByte() }) }
    }

    @Test
    fun `rejects a total of zero or above the limit`() {
        assertLinkFails(Reason.EMPTY_MESSAGE) { reassembler().add(frag(0xC0, 0, 0, 5)) }
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { reassembler(1024).add(frag(0x80, 0, 1025, 15)) }
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { reassembler(1 shl 20).add(frag(0x80, 0, (1L shl 20) + 1, 15)) }
        // Would be negative as a signed int.
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { reassembler(1 shl 20).add(frag(0x80, 0, 0xFFFFFFFFL, 15)) }
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { reassembler(1 shl 20).add(frag(0x80, 0, 0x80000001L, 15)) }
        assertNull(reassembler(1024).add(frag(0x80, 0, 1024, 15)))
    }

    @Test
    fun `rejects more bytes than the total`() {
        assertLinkFails(Reason.FRAGMENT_OVERRUN) { reassembler().add(frag(0xC0, 0, 4, 5)) }
        val r = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_OVERRUN) { r.add(frag(0x40, 1, payload = 6)) }
        val noLast = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_OVERRUN) { noLast.add(frag(0, 1, payload = 6)) }
    }

    @Test
    fun `rejects LAST that does not complete the total and completion without LAST`() {
        assertLinkFails(Reason.FRAGMENT_EARLY_LAST) { reassembler().add(frag(0xC0, 0, 10, 5)) }
        val early = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_EARLY_LAST) { early.add(frag(0x40, 1, payload = 4)) }
        assertLinkFails(Reason.FRAGMENT_MISSING_LAST) { reassembler().add(frag(0x80, 0, 5, 5)) }
        val missing = reassembler().apply { add(frag(0x80, 0, 10, 5)) }
        assertLinkFails(Reason.FRAGMENT_MISSING_LAST) { missing.add(frag(0, 1, payload = 5)) }
    }

    @Test
    fun `a violation is final`() {
        val r = reassembler()
        assertLinkFails(Reason.FRAGMENT_BAD_SEQ) { r.add(frag(0xC0, 5, 3, 3)) }
        assertLinkFails(Reason.CLOSED) { r.add(frag(0xC0, 0, 3, 3)) }
    }

    @Test
    fun `a declared total does not allocate memory`() {
        // Thousands of 1 MiB declarations would need gigabytes if the length were trusted.
        val open = List(8_000) { reassembler(1 shl 20).apply { add(frag(0x80, 0, 1L shl 20, 15)) } }
        assertEquals(8_000, open.size)
    }

    @Test
    fun `a message of exactly 1 MiB passes`() {
        val m = ByteArray(1 shl 20).also { Random(3).nextBytes(it) }
        val r = reassembler(1 shl 20)
        val parts = Fragmenter().split(m, 182)
        for (p in parts.dropLast(1)) assertNull(r.add(p))
        assertArrayEquals(m, r.add(parts.last()))
    }

    /** A second, deliberately different implementation of the acceptance rules, over a whole list of fragments. */
    private fun model(fragments: List<ByteArray>, max: Int): Pair<List<ByteArray>, Boolean> {
        val done = ArrayList<ByteArray>()
        var want = -1L
        var got = ByteArray(0)
        for ((i, f) in fragments.withIndex()) {
            if (f.isEmpty()) return done to false
            val h = f[0].toInt() and 0xff
            if (h % 64 != i % 64) return done to false
            val body: ByteArray
            if (h >= 128) {
                if (want >= 0 || f.size < 6) return done to false
                want = java.nio.ByteBuffer.wrap(f, 1, 4).int.toLong() and 0xffffffffL
                if (want !in 1..max) return done to false
                body = f.drop(5).toByteArray()
            } else {
                if (want < 0 || f.size < 2) return done to false
                body = f.drop(1).toByteArray()
            }
            got += body
            val isLast = (h / 64) % 2 == 1
            if (got.size > want || isLast != (got.size.toLong() == want)) return done to false
            if (isLast) {
                done += got
                got = ByteArray(0)
                want = -1
            }
        }
        return done to true
    }

    @Test
    fun `fuzz against an independent model`() {
        val rnd = Random(20261123)
        var rejected = 0
        var accepted = 0
        repeat(20_000) {
            val f = Fragmenter()
            val stream = ArrayList<ByteArray>()
            repeat(1 + rnd.nextInt(4)) {
                stream += f.split(ByteArray(1 + rnd.nextInt(300)).also(rnd::nextBytes), 20 + rnd.nextInt(60))
            }
            if (rnd.nextInt(4) != 0) repeat(1 + rnd.nextInt(2)) { mutate(stream, rnd) }
            val (expected, ok) = model(stream, 256)
            val r = reassembler(256)
            val actual = ArrayList<ByteArray>()
            var actualOk = true
            for (p in stream) {
                try {
                    r.add(p)?.let(actual::add)
                } catch (_: LinkException) {
                    actualOk = false
                    break
                }
            }
            assertEquals(ok, actualOk)
            assertEquals(expected.size, actual.size)
            for (i in expected.indices) assertArrayEquals(expected[i], actual[i])
            if (ok) accepted++ else rejected++
        }
        assertTrue(rejected > 5_000 && accepted > 1_000) { "weak fuzz: $accepted accepted, $rejected rejected" }
    }

    private fun mutate(stream: MutableList<ByteArray>, rnd: Random) {
        if (stream.isEmpty()) return
        val i = rnd.nextInt(stream.size)
        val f = stream[i]
        when (rnd.nextInt(8)) {
            0 -> stream.removeAt(i)
            1 -> stream.add(i, f.copyOf())
            2 -> stream[i] = f.copyOf(rnd.nextInt(f.size + 1))
            3 -> stream[i] = f + ByteArray(1 + rnd.nextInt(5))
            4 -> if (f.isNotEmpty()) stream[i] = f.copyOf().also { it[0] = (it[0].toInt() xor (1 shl rnd.nextInt(8))).toByte() }
            5 -> if (f.size > 4) stream[i] = f.copyOf().also { it[1 + rnd.nextInt(4)] = rnd.nextInt(256).toByte() }
            6 -> stream[i] = ByteArray(rnd.nextInt(30)).also(rnd::nextBytes)
            7 -> java.util.Collections.swap(stream, i, rnd.nextInt(stream.size))
        }
    }
}
