package dev.simbridge.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Random

class WireTest {
    private val clock = FakeClock()

    private fun raw(type: Int, length: Int, payload: ByteArray = ByteArray(length.coerceIn(0, 4096)), magic: Int = 0x5342, version: Int = 1, id: Int = 7): ByteArray =
        ByteBuffer.allocate(12 + payload.size).putShort(magic.toShort()).put(version.toByte()).put(type.toByte())
            .putInt(id).putInt(length).put(payload).array()

    private fun reader(bytes: ByteArray, stepMs: Long = 0, chunk: Int = Int.MAX_VALUE) =
        FrameIo(ScriptLink(bytes, clock, stepMs, chunk), clock.read)

    private fun refused(bytes: ByteArray) = assertThrows(WireException::class.java) { reader(bytes).read(1000) }

    /** The bytes on the wire, written by hand. */
    @Test fun goldenBytes() {
        val (a, b) = MemoryLink.pair()
        FrameIo(a).write(Frame(MsgType.PING, 0x01020304, byteArrayOf(9, 8)))
        val buf = ByteArray(64)
        val n = b.read(buf, 0, 64, 100)
        assertEquals("534201100102030400000002" + "0908", buf.copyOf(n).joinToString("") { "%02x".format(it) })
    }

    @Test fun everyTypeRoundTripsAtItsLimits() {
        for (type in MsgType.entries) for (size in setOf(type.payload.first, type.payload.last)) {
            val (a, b) = MemoryLink.pair(chunk = 3)
            val payload = ByteArray(size) { it.toByte() }
            FrameIo(a).write(Frame(type, -1, payload))
            val f = FrameIo(b).read(1000)!!
            assertEquals(type, f.type)
            assertEquals(-1, f.id)
            assertArrayEquals(payload, f.payload)
        }
        assertEquals(MsgType.entries.size, MsgType.entries.map { it.code }.toSet().size)
    }

    @Test fun refusesWrongHeader() {
        assertEquals(ErrorCode.BAD_FRAME, refused(raw(16, 0, magic = 0x5343)).code)
        assertEquals(ErrorCode.UNSUPPORTED_VERSION, refused(raw(16, 0, version = 2)).code)
        assertEquals(ErrorCode.UNSUPPORTED_VERSION, refused(raw(16, 0, version = 0)).code)
        assertEquals(ErrorCode.BAD_FRAME, refused(raw(0, 0)).code)
        assertEquals(ErrorCode.BAD_FRAME, refused(raw(200, 0)).code)
    }

    @Test fun refusesWrongLengthBeforeReadingThePayload() {
        for (type in MsgType.entries) {
            for (length in listOf(type.payload.first - 1, type.payload.last + 1, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
                val link = ScriptLink(raw(type.code, length), clock, 0, Int.MAX_VALUE)
                assertThrows("$type $length", WireException::class.java) { FrameIo(link, clock.read).read(1000) }
                assertEquals("only the header was read", Wire.HEADER_BYTES, link.largestRead)
            }
        }
    }

    @Test fun cannotEvenBuildAnOversizedFrame() {
        assertThrows(IllegalArgumentException::class.java) { Frame(MsgType.PING, 0, ByteArray(33)) }
    }

    @Test fun endBetweenFramesIsNullInsideAFrameIsAnError() {
        val full = raw(MsgType.PING.code, 5)
        assertNull(reader(ByteArray(0)).read(1000))
        for (cut in 1 until full.size) assertThrows("$cut", EOFException::class.java) { reader(full.copyOf(cut)).read(1000) }
    }

    @Test fun aSlowFrameTimesOut() {
        val bytes = raw(MsgType.PING.code, 32)
        // One byte per second: each read is quick enough, the frame as a whole is not.
        assertThrows(SocketTimeoutException::class.java) { reader(bytes, stepMs = 1_000, chunk = 1).read(90_000) }
        assertEquals(32, reader(bytes, stepMs = 10, chunk = 1).read(90_000)!!.payload.size)
    }

    @Test fun randomBytesNeverDoAnythingElseThanRefuse() {
        val random = Random(42)
        repeat(20_000) {
            val bytes = ByteArray(random.nextInt(80)).also(random::nextBytes)
            if (it % 2 == 0 && bytes.size >= 3) { // get past magic and version half of the time
                bytes[0] = 0x53
                bytes[1] = 0x42
                bytes[2] = 1
            }
            try {
                reader(bytes).read(1000)
            } catch (_: java.io.IOException) {
            }
        }
    }

    @Test fun errorTextIsShortAndPrintable() {
        val f = Frame.error(3, ErrorCode.FAILED, "سلام\n" + "x".repeat(5000))
        assertEquals(MsgType.ERROR.payload.last, f.payload.size)
        val e = RemoteError.of(f)
        assertEquals(ErrorCode.FAILED, e.code)
        assertTrue(e.message!!.all { it in ' '..'~' })
        assertEquals(ErrorCode.UNKNOWN, RemoteError.of(Frame(MsgType.ERROR, 0, byteArrayOf(0x7f, 0, 10))).code)
    }

    // --- Fields ---

    @Test fun fieldsRoundTrip() {
        val m = linkedMapOf("uid" to "2000", "app_version" to "0.0.1 = x", "empty" to "")
        assertEquals(m, Fields.decode(Fields.encode(m)))
        assertEquals(emptyMap<String, String>(), Fields.decode(ByteArray(0)))
    }

    @Test fun fieldsRefuseMalformedInput() {
        val bad = listOf(
            "x", "=1", "Uid=1", "a=1\na=2", "a=1\n", "\na=1", "a=\u0001", "a=\u00e9", "a b=1",
            "a=" + "x".repeat(129), "a".repeat(33) + "=1", (1..33).joinToString("\n") { "k$it=1" },
        )
        for (s in bad) assertThrows(s, WireException::class.java) { Fields.decode(s.toByteArray(Charsets.ISO_8859_1)) }
        assertEquals(32, Fields.decode((1..32).joinToString("\n") { "k$it=1" }.toByteArray()).size)
        assertThrows(IllegalArgumentException::class.java) { Fields.encode(mapOf("a" to "x\ny=1")) }
    }

    // --- Handshake values ---

    @Test fun versionChoice() {
        assertEquals(1, Handshake.choose(1, 1))
        assertEquals(9, Handshake.choose(1, 10))
        assertEquals("an older peer", 2, Handshake.choose(1, 2))
        assertEquals(3, Handshake.choose(2, 5, min = 1, max = 3))
        assertEquals(9, Handshake.choose(2, 9))
        assertNull(Handshake.choose(10, 10))
        assertNull(Handshake.choose(0, 0))
        assertNull(Handshake.choose(0, 1))
        assertNull(Handshake.choose(2, 1))
        assertNull(Handshake.choose(1, 1, min = 2, max = 3))
    }

    /** Reference values computed with Python's hmac module. */
    @Test fun proofsMatchAnIndependentHmac() {
        val token = ByteArray(32) { it.toByte() }
        val hello = byteArrayOf(1, 1) + ByteArray(32) { 0xaa.toByte() }
        val nonceS = ByteArray(32) { 0xbb.toByte() }
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        assertEquals("84bcc1ecd196a1204d203dc49bf2340a0dcefa5ccaa591d9dbf4f7f262ef005d", hex(Handshake.serverProof(token, hello, 1, nonceS)))
        assertEquals("6641d5142ba2ec1f96f58333e88f445744b9ae78a05250315d28c79dfface9aa", hex(Handshake.appProof(token, hello, 1, nonceS)))
        assertNotEquals(hex(Handshake.serverProof(token, hello, 1, nonceS)), hex(Handshake.serverProof(token, hello, 2, nonceS)))
    }
}
