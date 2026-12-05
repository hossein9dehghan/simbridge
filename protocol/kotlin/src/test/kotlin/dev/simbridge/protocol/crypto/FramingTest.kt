package dev.simbridge.protocol.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

class FramingTest {
    @Test
    fun `frames round trip over a stream`() {
        val records = listOf(ByteArray(0), "abc".toByteArray(), ByteArray(70_000) { it.toByte() }, ByteArray(Records.MAX_SIZE))
        val out = ByteArrayOutputStream()
        records.forEach { Framing.write(out, it) }
        assertEquals("00000003616263", Framing.encode("abc".toByteArray()).hex())

        val input = OneByteAtATime(out.toByteArray())
        for (record in records) assertArrayEquals(record, Framing.read(input))
        assertNull(Framing.read(input))
    }

    @Test
    fun `truncated and oversized frames are rejected`() {
        val frame = Framing.encode("hello".toByteArray())
        assertThrows(EOFException::class.java) { Framing.read(ByteArrayInputStream(frame.copyOf(2))) }
        assertThrows(EOFException::class.java) { Framing.read(ByteArrayInputStream(frame.copyOf(frame.size - 1))) }

        val tooLong = byteArrayOf(0x00, 0x10, 0x00, 0x01) // 1 MiB + 1
        val e = assertThrows(RecordException::class.java) { Framing.read(ByteArrayInputStream(tooLong)) }
        assertEquals(RecordException.Reason.MALFORMED, e.reason)
        assertThrows(RecordException::class.java) { Framing.read(ByteArrayInputStream("ffffffff".hex())) }
        assertThrows(IllegalArgumentException::class.java) { Framing.encode(ByteArray(Records.MAX_SIZE + 1)) }
    }

    /** Worst-case stream: every read returns a single byte. */
    private class OneByteAtATime(private val data: ByteArray) : InputStream() {
        private var position = 0

        override fun read(): Int = if (position < data.size) data[position++].toInt() and 0xff else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val c = read()
            if (c < 0) return -1
            b[off] = c.toByte()
            return 1
        }
    }
}
