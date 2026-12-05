package dev.simbridge.link.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioMessagesTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `bytes of the spec`() {
        assertArrayEquals(hex("01 00 61 62"), AudioMessage.start(0, "ab"))
        assertArrayEquals(hex("02 fffffffe 0102"), AudioMessage.media(0xfffffffeL, byteArrayOf(1, 2)))
        assertArrayEquals(hex("03"), AudioMessage.stop())
        (AudioMessage.parse(hex("01 01 61")) as AudioMessage.Start).let { assertEquals(1 to "a", it.codec to it.callId) }
        (AudioMessage.parse(hex("02 80000001 07")) as AudioMessage.Media).let { assertEquals(0x80000001L to 7, it.index to it.frame.single().toInt()) }
        assertTrue(AudioMessage.parse(hex("03")) is AudioMessage.Stop)
    }

    @Test
    fun `limits`() {
        assertEquals(64, (AudioMessage.parse(AudioMessage.start(0, "x".repeat(64))) as AudioMessage.Start).callId.length)
        for (bad in listOf("", "00", "04", "01", "01 00", "01 00 ff", "01 00 c3", "02", "02 00000000", "02 000000 01", "03 00", "81 00 61")) {
            assertNull(bad, AudioMessage.parse(hex(bad)))
        }
        assertNull(AudioMessage.parse(AudioMessage.start(0, "x".repeat(65))))
        assertNull("bytes, not characters", AudioMessage.parse(AudioMessage.start(0, "é".repeat(33))))
    }

    @Test
    fun `PCM passes through and is concealed by fading`() {
        val pcm = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(320) { putShort(if (it % 2 == 0) 1_000 else -1_000) } }.array()
        val d = PcmCodec.decoder()
        assertTrue(d.conceal().all { it == 0.toByte() })
        assertArrayEquals(pcm, d.decode(PcmCodec.encoder().encode(pcm)!!))
        fun first(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getShort().toInt()
        assertEquals(500, first(d.conceal()))
        assertEquals(250, first(d.conceal()))
        assertEquals(640..640, PcmCodec.frameBytes)
    }
}
