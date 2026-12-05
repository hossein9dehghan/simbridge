package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.link.LinkException.Reason
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.Random

class StreamsTest {
    /** Returns at most one byte per read, like a slow network. */
    private class Trickle(private val data: ByteArray) : InputStream() {
        private var i = 0
        override fun read(): Int = if (i < data.size) data[i++].toInt() and 0xff else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val v = read()
            if (v < 0) return -1
            b[off] = v.toByte()
            return 1
        }
    }

    @Test
    fun `preface bytes`() {
        assertEquals(Channel.CONTROL, Preface.channel(0x43))
        assertEquals(Channel.AUDIO, Preface.channel(0x41))
        assertEquals(0x43.toByte(), Preface.byte(Channel.CONTROL))
        assertEquals(0x41.toByte(), Preface.byte(Channel.AUDIO))
        for (b in 0..255) if (b != 0x43 && b != 0x41) assertLinkFails(Reason.BAD_PREFACE) { Preface.channel(b.toByte()) }
    }

    @Test
    fun `reads consecutive frames, also byte by byte`() {
        val a = ByteArray(100_000).also { Random(1).nextBytes(it) }
        val b = byteArrayOf(7)
        for (input in listOf(ByteArrayInputStream(Framing.encode(a) + Framing.encode(b)), Trickle(Framing.encode(a) + Framing.encode(b)))) {
            assertArrayEquals(a, FrameReader.read(input, 1 shl 20))
            assertArrayEquals(b, FrameReader.read(input, 1 shl 20))
            assertNull(FrameReader.read(input, 1 shl 20))
        }
    }

    @Test
    fun `limit is enforced on the declared length before reading the body`() {
        val body = ByteArray(1024)
        assertArrayEquals(body, FrameReader.read(ByteArrayInputStream(Framing.encode(body)), 1024))
        // Header only: reading on would report TRUNCATED instead.
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { FrameReader.read(ByteArrayInputStream(byteArrayOf(0, 0, 4, 1)), 1024) }
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { FrameReader.read(ByteArrayInputStream(byteArrayOf(0, 16, 0, 1)), 1 shl 20) }
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { FrameReader.read(ByteArrayInputStream(byteArrayOf(-1, -1, -1, -1)), 1 shl 20) }
        assertLinkFails(Reason.MESSAGE_TOO_LARGE) { FrameReader.read(ByteArrayInputStream(byteArrayOf(-128, 0, 0, 1)), 1 shl 20) }
    }

    @Test
    fun `empty and truncated frames are rejected`() {
        assertLinkFails(Reason.EMPTY_MESSAGE) { FrameReader.read(ByteArrayInputStream(ByteArray(4)), 1024) }
        for (n in 1..3) assertLinkFails(Reason.TRUNCATED) { FrameReader.read(ByteArrayInputStream(ByteArray(n)), 1024) }
        assertLinkFails(Reason.TRUNCATED) { FrameReader.read(ByteArrayInputStream(byteArrayOf(0, 0, 0, 5, 1, 2, 3, 4)), 1024) }
    }
}
