package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Ping
import dev.simbridge.protocol.v1.SmsHistoryPage
import dev.simbridge.protocol.v1.SmsMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GattLinkTest {
    private val w = World()

    /** The central: one notification may be in flight; [deliver] acknowledges it. */
    private inner class Central(val key: SoftwareKeyAgreement, mtu: Int = 185, enable: Boolean = true) {
        val inFlight = ArrayDeque<ByteArray>()
        var disconnected = 0
        var endings = 0
        var notifyOk = true
        val link: GattLink? = GattLink.open(w.server, { if (notifyOk) inFlight.addLast(it); notifyOk }, ending = { endings++ }) { disconnected++ }
        val limit = (mtu - 3).coerceIn(20, 512)
        private val fragmenter = Fragmenter()
        private val reassembler = Reassembler { 1 shl 20 }
        private val initiator = Initiator(key, w.rKey.publicKey, HandshakeMode.RESUME)
        lateinit var session: Session

        init {
            if (link != null) {
                if (mtu != 23) link.onMtu(mtu)
                if (enable) link.onNotificationsEnabled(true)
            }
        }

        fun write(message: ByteArray) = fragmenter.split(message, limit).all { link!!.onWrite(it) }

        fun receive(): ByteArray {
            while (true) {
                assertEquals(1, inFlight.size, "exactly one notification in flight")
                val f = inFlight.removeFirst()
                assertTrue(f.size <= limit)
                val m = reassembler.add(f)
                link!!.onNotificationSent(true)
                if (m != null) return m
            }
        }

        fun handshake() {
            assertTrue(write(initiator.clientHello()))
            initiator.readServerHello(receive())
            val fin = initiator.readServerFinished(receive())
            session = fin.session
            assertTrue(write(fin.clientFinished))
        }

        fun seal(e: Envelope) = session.sealer(Channel.CONTROL).seal(e.toByteArray())
        fun open(): Envelope = Envelope.parseFrom(session.opener(Channel.CONTROL).open(receive()))
    }

    private fun ping() = Envelope.newBuilder().setRequestId(1).setPing(Ping.getDefaultInstance()).build()

    @Test
    fun `handshake, requests and large pages at several MTUs`() {
        for (mtu in listOf(23, 185, 517, 1000)) {
            val c = Central(w.pairedPhone(), mtu)
            c.handshake()
            c.write(c.seal(ping()))
            assertEquals(Envelope.PayloadCase.PONG, c.open().payloadCase)
            val page = SmsHistoryPage.newBuilder()
            repeat(50) { page.addMessages(SmsMessage.newBuilder().setId(it + 1L).setBody("x".repeat(200))) }
            assertNotNull(w.listener.sessions.last().send(Envelope.newBuilder().setSmsHistoryPage(page)))
            assertEquals(50, c.open().smsHistoryPage.messagesCount)
            assertTrue(c.inFlight.isEmpty())
            assertEquals(0, c.disconnected)
            c.link!!.onDisconnected()
        }
    }

    @Test
    fun `write before notifications are enabled is refused`() {
        val c = Central(w.pairedPhone(), enable = false)
        // Only the start of a message: nothing but the missing subscription can be wrong with it.
        assertFalse(c.link!!.onWrite(byteArrayOf(0x80.toByte(), 0, 0, 0, 100, 1)))
        assertEquals(1, c.disconnected)
        assertFalse(c.link.onWrite(byteArrayOf(0xC1.toByte(), 0, 0, 0, 1, 1)))
        assertEquals(1, c.disconnected)
    }

    @Test
    fun `fragment violations and oversize pre-auth totals disconnect`() {
        val bad = listOf(
            byteArrayOf(), byteArrayOf(0x00, 1), byteArrayOf(0x81.toByte(), 0, 0, 0, 5, 1),
            byteArrayOf(0x80.toByte(), 0, 0, 4, 1, 1), byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 1),
        )
        for (b in bad) {
            val c = Central(w.pairedPhone())
            assertFalse(c.link!!.onWrite(b))
            assertEquals(1, c.endings)
        }
        assertEquals(0, w.server.pendingCount)
    }

    @Test
    fun `turning notifications off or a failed notification ends the connection`() {
        val off = Central(w.pairedPhone()).also { it.handshake() }
        off.link!!.onNotificationsEnabled(false)
        assertEquals(1, off.endings)
        val failSent = Central(w.pairedPhone()).also { it.handshake() }
        failSent.write(failSent.seal(ping()))
        failSent.link!!.onNotificationSent(false)
        assertEquals(1, failSent.endings)
        val failStart = Central(w.pairedPhone()).also { it.handshake() }
        failStart.notifyOk = false
        failStart.write(failStart.seal(ping()))
        assertEquals(1, failStart.endings)
        assertEquals(1, failStart.disconnected, "at once: there is nothing to wait for")
    }

    @Test
    fun `state is dropped on disconnect and fresh on reconnect`() {
        val key = w.pairedPhone()
        val c = Central(key).also { it.handshake() }
        c.link!!.onDisconnected()
        assertTrue(w.server.controlSessions().isEmpty())
        assertFalse(c.link.onWrite(byteArrayOf(0)))
        val again = Central(key).also { it.handshake() } // sequence numbers start at 0 again
        again.write(again.seal(ping()))
        again.open()
    }

    @Test
    fun `half a message is dropped with its connection`() {
        val c = Central(w.pairedPhone())
        c.link!!.onWrite(byteArrayOf(0x80.toByte(), 0, 0, 0, 100, 1, 2, 3))
        c.link.onDisconnected()
        assertEquals(0, w.server.pendingCount)
    }

    @Test
    fun `the fourth unauthenticated central is disconnected at once`() {
        repeat(3) { assertNotNull(Central(w.pairedPhone()).link) }
        val fourth = Central(w.pairedPhone())
        assertNull(fourth.link)
        assertEquals(1, fourth.disconnected)
    }

    @Test
    fun `a central that stops reading is dropped when the queue is full`() {
        val c = Central(w.pairedPhone()).also { it.handshake() }
        val s = w.listener.sessions.single()
        val big = Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().addMessages(SmsMessage.newBuilder().setBody("x".repeat(64_000))))
        var sent = 0
        while (s.send(big) != null) assertTrue(++sent < 60)
        assertEquals(1, c.endings)
        assertTrue(sent in 30..40)
    }

    @Test
    fun `messages after the handshake are at most 64 KiB in both directions`() {
        val c = Central(w.pairedPhone(), mtu = 517).also { it.handshake() }
        val s = w.listener.sessions.single()
        fun page(body: Int) = Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().addMessages(SmsMessage.newBuilder().setBody("x".repeat(body))))
        fun recordSize(body: Int) = page(body).setRequestId(1).build().serializedSize + 25
        val largest = (64_000..65_536).last { recordSize(it) <= 65_536 }
        assertEquals(65_536, recordSize(largest))
        assertNull(s.send(page(largest + 1)))
        assertTrue(s.isOpen)
        // The refused one used up a request id, but no record counter.
        assertTrue(s.sendRaw(page(largest).setRequestId(1).build()))
        assertEquals(largest, c.open().smsHistoryPage.getMessages(0).body.length)

        val request = w.listener.requests
        assertTrue(c.write(c.seal(page(largest).setRequestId(1).build())))
        assertEquals(1, request.size)
        assertFalse(c.link!!.onWrite(byteArrayOf(((3 + 0) or 0x80).toByte(), 0, 1, 0, 1, 1)))
        assertEquals(1, c.endings)
        assertEquals(CloseReason.PROTOCOL_VIOLATION, w.listener.closes.single())
    }

    private val reset = byteArrayOf(0)
    private fun Central.takeReset() {
        assertTrue(inFlight.removeFirst().contentEquals(reset))
        assertEquals(0, disconnected, "the reset goes out first")
        link!!.onNotificationSent(true)
        assertEquals(1, disconnected)
        assertTrue(inFlight.isEmpty())
    }

    @Test
    fun `a session that R ends is reset before the connection is cancelled, and refuses what comes`() {
        val c = Central(w.pairedPhone()).also { it.handshake() }
        w.listener.sessions.single().close()
        assertEquals(1, c.endings)
        assertFalse(c.write(byteArrayOf(1, 2, 3)), "an error, not a success")
        c.takeReset()
        assertFalse(c.write(byteArrayOf(1, 2, 3)))
        assertTrue(c.link!!.wasSession && !c.link.isSuperseded)
        for (before in listOf(emptyList(), listOf(byteArrayOf(0x80.toByte(), 0, 0, 0, 9, 1)))) { // also in the middle of a message
            val old = Reassembler { 1024 }
            before.forEach { assertNull(old.add(it)) }
            org.junit.jupiter.api.Assertions.assertThrows(LinkException::class.java, { old.add(byteArrayOf(0)) }, "an iPhone that does not know the reset")
        }
    }

    @Test
    fun `the reset waits for what is on its way, and what waited behind it is dropped`() {
        val c = Central(w.pairedPhone()).also { it.handshake() }
        val s = w.listener.sessions.single()
        s.send(Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().addMessages(SmsMessage.newBuilder().setBody("x".repeat(3_000)))))
        s.close()
        assertEquals(1, c.inFlight.size)
        c.inFlight.removeFirst()
        c.link!!.onNotificationSent(true)
        c.takeReset()
        assertEquals(0, w.awake.open)
    }

    @Test
    fun `a stack that confirms nothing is told anyway`() {
        val c = Central(w.pairedPhone()).also { it.handshake() }
        val s = w.listener.sessions.single()
        s.send(Envelope.newBuilder().setPing(Ping.getDefaultInstance()))
        s.close()
        assertEquals(0, c.disconnected)
        c.link!!.forceEnding()
        assertEquals(1, c.disconnected)
        assertTrue(c.inFlight.last().contentEquals(reset))
        c.link.forceEnding()
        c.link.onNotificationSent(true)
        c.link.onNotificationSent(true)
        assertEquals(1, c.disconnected, "once")
        assertEquals(2, c.inFlight.size)
    }

    @Test
    fun `a reset that cannot be sent does not stop the rest, and nobody is told on a lost link`() {
        val c = Central(w.pairedPhone()).also { it.handshake() }
        c.notifyOk = false
        c.link!!.end()
        assertEquals(1, c.disconnected)
        val lost = Central(w.pairedPhone()).also { it.handshake() }
        lost.link!!.onDisconnected()
        assertEquals(listOf(0, 0, 0), listOf(lost.disconnected, lost.endings, lost.inFlight.size))
        val during = Central(w.pairedPhone()).also { it.handshake() }
        during.link!!.end()
        during.link.onDisconnected()
        during.link.forceEnding()
        assertEquals(0, during.disconnected)
        assertEquals(1, during.inFlight.size)
    }

    @Test
    fun `a replaced session is reset too, and known as replaced while the new one lives`() {
        val key = w.pairedPhone()
        val old = Central(key).also { it.handshake() }
        val new = Central(key).also { it.handshake() }
        assertTrue(old.inFlight.single().contentEquals(reset))
        assertTrue(old.link!!.isSuperseded)
        assertFalse(new.link!!.isSuperseded)
        new.link.end()
        assertFalse(old.link.isSuperseded || new.link.isSuperseded)
    }

    @Test
    fun `the 20 seconds begin when the message was handed over, or when nothing moves any more`() {
        val c = Central(w.pairedPhone(), mtu = 23).also { it.handshake() }
        val s = w.listener.sessions.single()
        fun push(size: Int) = s.send(
            Envelope.newBuilder().setSmsReceived(dev.simbridge.protocol.v1.SmsReceived.newBuilder().setMessage(SmsMessage.newBuilder().setBody("x".repeat(size)))),
        )
        push(1_000)
        repeat(30) { // slow, but it moves
            w.clock.ms += 10_000
            w.server.poll()
            c.inFlight.removeFirst()
            c.link!!.onNotificationSent(true)
        }
        assertFalse(c.link!!.isClosed)
        w.clock.ms += 19_999
        w.server.poll()
        assertFalse(c.link.isClosed)
        w.clock.ms += 1
        w.server.poll()
        assertTrue(c.link.isClosed, "stuck")
        assertEquals(CloseReason.NO_ACK, w.listener.closes.single())
        assertEquals(0, w.awake.open)

        val d = Central(w.pairedPhone()).also { it.handshake() }
        w.listener.sessions.last().let { second ->
            second.send(Envelope.newBuilder().setSmsReceived(dev.simbridge.protocol.v1.SmsReceived.getDefaultInstance()))
            w.clock.ms += 15_000
            d.open() // handed over now
            assertEquals(1, w.awake.open, "still unconfirmed")
            w.clock.ms += 10_000
            second.send(Envelope.newBuilder().setPing(Ping.getDefaultInstance()))
            d.open() // what moves behind it does not give it more time
            w.clock.ms += 9_999
            w.server.poll()
            assertFalse(d.link!!.isClosed)
            w.clock.ms += 1
            w.server.poll()
            assertTrue(d.link.isClosed)
        }
    }

    @Test
    fun `the CPU is kept awake until a message was handed over`() {
        val c = Central(w.pairedPhone()).also { it.handshake() }
        assertEquals(0, w.awake.open)
        w.listener.sessions.single().send(Envelope.newBuilder().setCallState(dev.simbridge.protocol.v1.CallState.getDefaultInstance()))
        assertEquals(1, w.awake.open)
        c.open()
        assertEquals(0, w.awake.open)
        w.listener.sessions.single().send(Envelope.newBuilder().setCallState(dev.simbridge.protocol.v1.CallState.getDefaultInstance()))
        c.link!!.onDisconnected()
        assertEquals(0, w.awake.open)
        assertFalse(c.link.send(byteArrayOf(1)))
        assertEquals(0, w.awake.open)
    }

    @Test
    fun `Unpair reaches the central before the connection ends`() {
        val c = Central(w.pairedPhone(), mtu = 23).also { it.handshake() }
        w.server.unpair(c.key.publicKey)
        assertEquals(0, c.disconnected)
        assertFalse(c.write(c.seal(ping())), "there is no session any more")
        assertEquals(Envelope.PayloadCase.UNPAIR, c.open().payloadCase)
        c.link!!.onDisconnected()
        assertNull(w.server.nextDelayMs())
    }

    @Test
    fun `an MTU change applies from the next message on`() {
        val c = Central(w.pairedPhone(), mtu = 100).also { it.handshake() }
        val s = w.listener.sessions.single()
        s.send(Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().addMessages(SmsMessage.newBuilder().setBody("x".repeat(300)))))
        c.link!!.onMtu(23)
        assertEquals(97, c.inFlight.first().size)
        assertEquals(1, c.open().smsHistoryPage.messagesCount)
        s.send(Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().addMessages(SmsMessage.newBuilder().setBody("x".repeat(300)))))
        assertEquals(20, c.inFlight.first().size)
        c.open()
    }
}
