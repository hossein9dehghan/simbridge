package dev.simbridge.link.audio

import dev.simbridge.link.eventually
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class AudioSenderTest {
    private class FakeBacklog(@Volatile override var waiting: Int) : Backlog

    private val session = FakeAudioSession()
    private val encoded = CopyOnWriteArrayList<Int>()
    private var resets = 0
    private val encoder = object : AudioCodec.Encoder {
        override fun encode(pcm: ByteArray): ByteArray? {
            encoded += pcm[0].toInt()
            return pcm.takeIf { it[0] < 100 }
        }

        override fun reset() {
            resets++
        }
    }

    private fun AudioSender.offer(n: Int) = offer(n.toLong(), byteArrayOf(n.toByte()))
    private fun numbers() = session.sent.map { (AudioMessage.parse(it) as AudioMessage.Media).run { assertEquals(index, frame[0].toLong()); frame[0].toInt() } }

    @Test
    fun `while the network is stuck the oldest are dropped`() {
        val backlog = FakeBacklog(2)
        val s = AudioSender(session, backlog, encoder)
        val began = System.nanoTime()
        for (i in 1..20) s.offer(i)
        assertTrue("never blocks", System.nanoTime() - began < 1_000_000_000)
        Thread.sleep(50)
        assertTrue(session.sent.isEmpty())
        assertEquals(15L, s.dropped)
        backlog.waiting = 1
        eventually { session.sent.size == 5 }
        assertEquals((16..20).toList(), numbers())
        assertEquals("what is dropped is never encoded", (16..20).toList(), encoded)
    }

    @Test
    fun `stop sends STOP instead of what waits, also while stuck`() {
        val s = AudioSender(session, FakeBacklog(9), encoder)
        s.offer(7)
        s.stop()
        eventually { !session.isOpen }
        assertEquals(listOf(AudioMessage.STOP), session.sent.map { it.single().toInt() })
        s.offer(8)
        assertEquals(1, session.sent.size)
    }

    @Test
    fun `sends at once when there is room`() {
        val s = AudioSender(session, null, encoder)
        for (i in 1..5) {
            s.offer(i)
            eventually { session.sent.size == i }
        }
        assertEquals((1..5).toList(), numbers())
    }

    @Test
    fun `a frame that cannot be encoded is skipped, and the encoder starts anew after a long pause`() {
        val s = AudioSender(session, null, encoder)
        for (i in listOf(1, 100, 2, 12, 13, 24)) {
            s.offer(i)
            eventually { encoded.lastOrNull() == i }
        }
        eventually { session.sent.size == 5 }
        assertEquals(listOf(1, 2, 12, 13, 24), numbers())
        // 1 to 100, 13 to 24; 2 to 12 and the step back are none.
        assertEquals(2, resets)
    }

    @Test
    fun `finds the transport of a send`() {
        val mine = FakeBacklog(0)
        val (sent, found) = Backlog.find { Backlog.tell(mine); true }
        assertTrue(sent)
        assertSame(mine, found)
        assertNull(Backlog.find { false }.second)
        Backlog.tell(mine) // nobody asks
        assertFalse(Backlog.find { false }.first)
    }
}
