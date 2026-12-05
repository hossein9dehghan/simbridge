package dev.simbridge.link

import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error
import dev.simbridge.protocol.v1.SmsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingSmsTest {
    private val store = FakeStore()
    private val marks = MapWatermarks()
    private val incoming = IncomingSms(store, marks, window = 4)
    private val ble = FakeSession(TransportKind.GATT)
    private val ip = FakeSession(TransportKind.TCP, ble.peerStaticKey)
    private val peer = peerTag(ble.peerStaticKey)

    private fun active(s: FakeSession?) = incoming.onActiveChanged(ble.peerStaticKey, s)

    private fun close(s: FakeSession) {
        s.isOpen = false
        incoming.onClosed(s)
    }

    private fun FakeSession.ids() = pushedSms().map { it.id }

    private fun ack(s: FakeSession, id: Long) = s.sent.first { it.smsReceived.message.id == id }.let { incoming.onResponse(s, s.ackFor(it)) }

    @Test
    fun `a new phone gets only messages that arrive after pairing`() {
        store.rows += sms(1)
        store.rows += sms(2)
        incoming.onPaired(ble.peerStaticKey)
        active(ble)
        assertTrue(ble.sent.isEmpty())
        store.rows += sms(3)
        incoming.sync()
        assertEquals(listOf(3L), ble.ids())
        incoming.sync()
        assertEquals("not sent again while waiting", listOf(3L), ble.ids())
        assertTrue(ack(ble, 3))
        assertEquals(3L, marks.map[peer])
    }

    @Test
    fun `messages that arrived while away are sent on connection, also after a restart`() {
        marks.map[peer] = 5
        store.rows += listOf(sms(5), sms(6), sms(7))
        val restarted = IncomingSms(store, marks)
        restarted.onActiveChanged(ip.peerStaticKey, ip)
        assertEquals(listOf(6L, 7L), ip.ids())
        assertEquals(5L, marks.map[peer])
    }

    @Test
    fun `only inbox rows are pushed`() {
        marks.map[peer] = 0
        store.rows += sms(1, box = SmsMessage.Box.SENT)
        store.rows += sms(2)
        active(ip)
        assertEquals(listOf(2L), ip.ids())
    }

    @Test
    fun `the mark moves only over confirmed messages without gaps`() {
        marks.map[peer] = 0
        store.rows += (1L..3L).map { sms(it) }
        active(ip)
        ack(ip, 2)
        assertEquals(0L, marks.map[peer])
        ack(ip, 1)
        assertEquals(2L, marks.map[peer])
        assertFalse("a second Ack means nothing", ack(ip, 1))
        ack(ip, 3)
        assertEquals(3L, marks.map[peer])
        assertEquals(3, ip.sent.size)
    }

    @Test
    fun `at most one window is unconfirmed and acks let the rest through`() {
        marks.map[peer] = 0
        store.rows += (1L..10L).map { sms(it) }
        active(ip)
        assertEquals((1L..4L).toList(), ip.ids())
        (1L..10L).forEach { ack(ip, it) }
        assertEquals((1L..10L).toList(), ip.ids())
        assertEquals(10L, marks.map[peer])
    }

    @Test
    fun `when the active session closes the unconfirmed ones go to the new active session`() {
        marks.map[peer] = 0
        store.rows += (1L..3L).map { sms(it) }
        active(ip)
        ack(ip, 2)
        close(ip)
        active(ble)
        assertEquals("2 was confirmed", listOf(1L, 3L), ble.ids())
        ack(ble, 1)
        assertEquals(2L, marks.map[peer])
        ack(ble, 3)
        assertEquals(3L, marks.map[peer])
    }

    @Test
    fun `IP taking over does not repeat what BLE may still confirm`() {
        marks.map[peer] = 0
        store.rows += sms(1)
        active(ble)
        active(ip)
        assertTrue(ip.sent.isEmpty())
        store.rows += sms(2)
        incoming.sync()
        assertEquals("new ones on the active session only", listOf(2L), ip.ids())
        assertEquals(listOf(1L), ble.ids())
        ack(ble, 1)
        assertEquals(1L, marks.map[peer])
    }

    @Test
    fun `BLE closing while IP is active moves its unconfirmed ones to IP`() {
        marks.map[peer] = 0
        store.rows += sms(1)
        active(ble)
        active(ip)
        close(ble)
        assertEquals(listOf(1L), ip.ids())
    }

    @Test
    fun `a late ack of a closed session does not confirm the resent message`() {
        marks.map[peer] = 0
        store.rows += sms(1)
        active(ip)
        val old = ip.sent.single()
        close(ip)
        val ip2 = FakeSession(TransportKind.TCP, ip.peerStaticKey)
        active(ip2)
        assertEquals(old.requestId, ip2.sent.single().requestId)
        assertFalse(incoming.onResponse(ip, ip.ackFor(old)))
        assertEquals(0L, marks.map[peer])
    }

    @Test
    fun `nothing is sent without a connection or to a closed session`() {
        marks.map[peer] = 0
        active(ip)
        active(null)
        store.rows += sms(1)
        incoming.sync()
        assertTrue(ip.sent.isEmpty())
        ip.isOpen = false
        active(ip)
        assertTrue(ip.sent.isEmpty())
        active(ble)
        assertEquals(listOf(1L), ble.ids())
    }

    @Test
    fun `a refused push does not block later messages`() {
        marks.map[peer] = 0
        store.rows += sms(1)
        active(ip)
        val error = Envelope.newBuilder().setInReplyTo(ip.sent.single().requestId).setError(Error.getDefaultInstance()).build()
        assertTrue(incoming.onResponse(ip, error))
        assertEquals(1L, marks.map[peer])
        assertFalse(incoming.onResponse(ip, error.toBuilder().setInReplyTo(4711).build()))
    }

    @Test
    fun `deleted rows and reused ids do not lose messages`() {
        marks.map[peer] = 0
        store.rows += listOf(sms(1), sms(2))
        active(ip)
        ack(ip, 1)
        ack(ip, 2)
        store.rows.removeAll { it.id == 2L }
        incoming.sync()
        assertEquals(1L, marks.map[peer])
        store.rows += sms(2, body = "another")
        incoming.sync()
        assertEquals("another", ip.pushedSms().last().body)

        // The same while the push is still unconfirmed.
        store.rows.removeAll { it.id == 2L }
        incoming.sync()
        store.rows += sms(2, body = "third")
        incoming.sync()
        assertEquals("third", ip.pushedSms().last().body)
    }

    @Test
    fun `an id reused while the phone is away or before the deletion was noticed`() {
        marks.map[peer] = 0
        store.rows += listOf(sms(1), sms(2))
        active(ip)
        ack(ip, 1)
        ack(ip, 2)
        close(ip)
        active(null)
        store.rows.removeAll { it.id == 2L }
        incoming.sync() // nobody is connected
        store.rows += sms(2, date = 9000, body = "another")
        active(ble)
        assertEquals(listOf("another"), ble.pushedSms().map { it.body })

        // Deleted and reused between two looks, the push still unconfirmed: the older Ack must not confirm the new row.
        val old = ble.sent.last()
        store.rows.removeAll { it.id == 2L }
        store.rows += sms(2, date = 9500, body = "third")
        incoming.sync()
        incoming.sync()
        assertEquals(listOf("another", "third"), ble.pushedSms().map { it.body })
        assertFalse(incoming.onResponse(ble, ble.ackFor(old)))
        assertEquals(1L, marks.map[peer])
        assertTrue(incoming.onResponse(ble, ble.ackFor(ble.sent.last())))
        assertEquals(2L, marks.map[peer])
    }

    @Test
    fun `looking at the inbox while nobody is connected sets no mark`() {
        store.rows += sms(1)
        active(null)
        assertFalse(peer in marks.map)
        marks.map[peer] = 0
        incoming.sync()
        assertEquals(0L, marks.map[peer])
        active(ip)
        assertEquals(listOf(1L), ip.ids())
    }

    @Test
    fun `without READ_SMS nothing happens, and later only new messages are sent`() {
        store.denied = true
        store.rows += sms(1)
        incoming.onPaired(ip.peerStaticKey)
        active(ip)
        assertFalse(incoming.sync())
        assertNull(marks.map[peer])
        store.denied = false
        assertTrue(incoming.sync())
        assertTrue("old messages are history", ip.sent.isEmpty())
        store.rows += sms(2)
        incoming.sync()
        assertEquals(listOf(2L), ip.ids())
    }

    @Test
    fun `two phones are independent and unpairing forgets one`() {
        val other = FakeSession()
        marks.map[peer] = 0
        marks.map[peerTag(other.peerStaticKey)] = 1
        store.rows += listOf(sms(1), sms(2))
        active(ip)
        incoming.onActiveChanged(other.peerStaticKey, other)
        assertEquals(listOf(1L, 2L), ip.ids())
        assertEquals(listOf(2L), other.pushedSms().map { it.id })
        incoming.onUnpaired(ip.peerStaticKey)
        assertFalse(peer in marks.map)
        store.rows += sms(3)
        incoming.sync()
        assertEquals(2, ip.sent.size)
        assertEquals(2, other.sent.size)
    }

    @Test
    fun `pairing again starts over`() {
        marks.map[peer] = 0
        store.rows += listOf(sms(1), sms(2))
        active(ip)
        incoming.onPaired(ip.peerStaticKey)
        assertEquals(2L, marks.map[peer])
    }
}
