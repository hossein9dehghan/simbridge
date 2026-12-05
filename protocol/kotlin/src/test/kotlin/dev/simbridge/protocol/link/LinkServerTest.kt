package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.crypto.flip
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Ping
import dev.simbridge.protocol.v1.Pong
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.Unpair
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import dev.simbridge.protocol.v1.Error as ProtoError

class LinkServerTest {
    private val w = World()

    private fun pair(secret: ByteArray, key: SoftwareKeyAgreement = SoftwareKeyAgreement.generate(), kind: TransportKind = TransportKind.TCP) =
        w.phone(key, HandshakeMode.PAIR, secret, kind)

    // ------------------------------------------------------------ handshake

    @Test
    fun `resume handshake opens a session and exchanges envelopes`() {
        val key = w.pairedPhone()
        val p = w.connected(key)
        assertEquals(listOf("open TCP", "active TCP"), w.listener.log)
        assertEquals(0, w.server.pendingCount)
        assertArrayEquals(key.publicKey, w.listener.sessions.single().peerStaticKey)

        p.sendEnvelope { requestId = 7; sendSms = SendSms.newBuilder().setBody("x").build() }
        assertEquals("request SEND_SMS", w.listener.log.last())
        assertTrue(w.listener.requests.single().ack())
        assertFalse(w.listener.requests.single().ack(), "only one reply")
        val reply = p.receive()
        assertEquals(Envelope.PayloadCase.ACK, reply.payloadCase)
        assertEquals(7, reply.inReplyTo)
        assertTrue(p.transport.sent.isEmpty())

        val id = w.listener.sessions.single().send(Envelope.newBuilder().setSimList(SimList.getDefaultInstance()))
        val push = p.receive()
        assertEquals(id, push.requestId)
        assertEquals(0, push.inReplyTo)
    }

    @Test
    fun `unknown key is closed without a reply`() {
        val p = w.phone(SoftwareKeyAgreement.generate())
        assertNull(p.hello())
        assertTrue(p.transport.sent.isEmpty() && p.closed)
        assertEquals(0, w.server.pendingCount)
        assertEquals(listOf(CloseReason.HANDSHAKE_FAILED), w.listener.closes)
        assertTrue(w.listener.log.isEmpty())
    }

    @Test
    fun `pair handshake stores the key, burns the secret and allows resume`() {
        val offer = w.secrets.open()
        val key = SoftwareKeyAgreement.generate()
        val p = pair(offer.secret, key, TransportKind.GATT)
        p.handshake()
        assertEquals(listOf("paired", "open GATT", "active GATT"), w.listener.log)
        assertTrue(w.paired.isPaired(key.publicKey))
        assertEquals(PairingSecrets.Ended.USED, w.secrets.endedBecause())
        w.connected(key)

        val second = pair(offer.secret)
        assertNull(second.hello())
        assertTrue(second.closed && second.transport.sent.isEmpty())
    }

    @Test
    fun `nothing is stored or opened before ClientFinished verifies`() {
        val offer = w.secrets.open()
        val key = SoftwareKeyAgreement.generate()
        val p = pair(offer.secret, key)
        val finished = p.hello()!!
        assertFalse(w.paired.isPaired(key.publicKey))
        assertNull(w.secrets.endedBecause())
        assertTrue(w.listener.log.isEmpty())
        assertEquals(1, w.server.pendingCount)
        p.send(finished.flip(5))
        assertTrue(p.closed)
        assertFalse(w.paired.isPaired(key.publicKey))
        assertTrue(w.listener.log.isEmpty())
    }

    @Test
    fun `pair mode without an open or unexpired secret is closed without a reply`() {
        val closed = pair(ByteArray(16))
        assertNull(closed.hello())
        assertTrue(closed.closed && closed.transport.sent.isEmpty())

        val offer = w.secrets.open()
        w.clock.ms += PairingSecrets.LIFETIME_MS
        val expired = pair(offer.secret)
        assertNull(expired.hello())
        assertTrue(expired.closed && expired.transport.sent.isEmpty())
    }

    @Test
    fun `a secret that expires or is closed during the handshake does not pair`() {
        for (end in listOf<() -> Unit>({ w.clock.ms += 1 }, { w.secrets.close() }, { w.secrets.open() })) {
            val offer = w.secrets.open()
            w.clock.ms += PairingSecrets.LIFETIME_MS - 1
            val key = SoftwareKeyAgreement.generate()
            val p = pair(offer.secret, key)
            val finished = p.hello()!!
            end()
            p.send(finished)
            assertTrue(p.closed)
            assertFalse(w.paired.isPaired(key.publicKey))
        }
        assertTrue(w.listener.log.isEmpty())
    }

    @Test
    fun `two simultaneous pairings with one secret - only the first wins`() {
        val offer = w.secrets.open()
        val a = pair(offer.secret)
        val b = pair(offer.secret)
        val fa = a.hello()!!
        val fb = b.hello()!!
        a.send(fa)
        b.send(fb)
        assertFalse(a.closed)
        assertTrue(b.closed)
        assertEquals(1, w.paired.keys.size)
    }

    @Test
    fun `five failed pair handshakes burn the secret - wrong secret`() {
        val offer = w.secrets.open()
        repeat(5) {
            assertNull(w.secrets.endedBecause(), "burned after $it failures")
            // The attacker's Initiator notices the wrong secret itself, so send a guess.
            val p = pair(ByteArray(16))
            p.send(p.initiator.clientHello())
            assertEquals(2, p.transport.sent.size)
            p.send(byteArrayOf(0x04) + ByteArray(32))
            assertTrue(p.closed)
        }
        assertEquals(PairingSecrets.Ended.TOO_MANY_FAILURES, w.secrets.endedBecause())
        assertNull(pair(offer.secret).hello())
    }

    @Test
    fun `every pair handshake that reached ServerFinished and then ends counts once`() {
        w.secrets.open()
        val abandon = pair(ByteArray(16)).also { it.send(it.initiator.clientHello()) }
        abandon.connection!!.onTransportClosed()
        abandon.connection.onTransportClosed()
        val late = pair(ByteArray(16)).also { it.send(it.initiator.clientHello()) }
        w.clock.ms += 10_000
        w.server.poll()
        assertTrue(late.closed)
        val badMac = pair(ByteArray(16)).also { it.send(it.initiator.clientHello()) }
        badMac.send(byteArrayOf(4) + ByteArray(32))
        val malformed = pair(ByteArray(16)).also { it.send(it.initiator.clientHello()) }
        malformed.send(ByteArray(33))
        assertNull(w.secrets.endedBecause(), "four failures so far")
        val oversize = pair(ByteArray(16)).also { it.send(it.initiator.clientHello()) }
        oversize.send(ByteArray(1025))
        assertEquals(PairingSecrets.Ended.TOO_MANY_FAILURES, w.secrets.endedBecause())
    }

    @Test
    fun `a pair handshake that ends before ServerFinished does not count`() {
        val offer = w.secrets.open()
        repeat(6) {
            pair(ByteArray(16)).let { p -> p.send(p.initiator.clientHello().flip(10)); assertTrue(p.closed && p.transport.sent.isEmpty()) }
            pair(ByteArray(16)).let { p -> p.send(p.initiator.clientHello().copyOf(100)) }
            pair(ByteArray(16)).connection!!.onTransportClosed()
            pair(ByteArray(16)).let { p -> p.transport.refuse = true; p.send(p.initiator.clientHello()); assertTrue(p.closed) }
        }
        assertNull(w.secrets.endedBecause())
        pair(offer.secret).handshake()
        assertEquals(PairingSecrets.Ended.USED, w.secrets.endedBecause())
    }

    @Test
    fun `failed resume handshakes and connects without hello do not count against the secret`() {
        w.secrets.open()
        repeat(10) {
            w.phone(SoftwareKeyAgreement.generate()).hello()
            w.phone(SoftwareKeyAgreement.generate()).connection!!.onTransportClosed()
            val p = w.phone(w.pairedPhone())
            p.send(p.hello()!!.flip(3))
        }
        assertNull(w.secrets.endedBecause())
    }

    @Test
    fun `a pairing that cannot be stored fails and burns the secret`() {
        val offer = w.secrets.open()
        w.paired.failAdd = true
        val p = pair(offer.secret)
        p.handshake()
        assertTrue(p.closed)
        assertEquals(PairingSecrets.Ended.USED, w.secrets.endedBecause())
        assertTrue(w.listener.log.isEmpty())
    }

    @Test
    fun `pair mode is refused on audio connections, without using up attempts`() {
        val offer = w.secrets.open()
        repeat(6) {
            for (kind in listOf(TransportKind.TCP, TransportKind.L2CAP)) {
                val audio = w.phone(SoftwareKeyAgreement.generate(), HandshakeMode.PAIR, offer.secret, kind, Channel.AUDIO)
                assertNull(audio.hello())
                assertTrue(audio.closed && audio.transport.sent.isEmpty())
            }
        }
        assertNull(w.secrets.endedBecause())
    }

    @Test
    fun `control on L2CAP is closed at the preface`() {
        val offer = w.secrets.open()
        for (mode in HandshakeMode.entries) {
            val p = w.phone(w.pairedPhone(), mode, offer.secret.takeIf { mode == HandshakeMode.PAIR }, TransportKind.L2CAP)
            assertTrue(p.closed, "before any handshake message")
            assertNull(p.hello())
        }
        assertEquals(List(2) { CloseReason.PROTOCOL_VIOLATION }, w.listener.closes)
        assertEquals(0, w.server.pendingCount)
    }

    @Test
    fun `bad version, mode, type, points and lengths are closed without a reply`() {
        val key = w.pairedPhone()
        val mutations = listOf<(ByteArray) -> ByteArray>(
            { it.copyOf().also { m -> m[0] = 2 } }, { it.copyOf().also { m -> m[1] = 2 } }, { it.copyOf().also { m -> m[2] = 3 } },
            { it.copyOf().also { m -> m[2] = 0 } }, { it.flip(40) }, { it.flip(100) }, { it.copyOf(164) }, { it + 0 }, { byteArrayOf(1) }, { ByteArray(0) },
        )
        for (m in mutations) {
            val p = w.phone(key)
            p.send(m(p.initiator.clientHello()))
            assertTrue(p.closed && p.transport.sent.isEmpty())
        }
        assertTrue(w.listener.log.isEmpty())
        assertEquals(0, w.server.pendingCount)
    }

    @Test
    fun `an impostor without the private key cannot finish`() {
        val victim = w.pairedPhone()
        val attackerKey = SoftwareKeyAgreement.generate()
        // Claims the victim's S_I but holds another private key.
        val lying = object : dev.simbridge.protocol.crypto.StaticKeyAgreement {
            override val publicKey get() = victim.publicKey
            override fun agree(peerPublic: ByteArray) = attackerKey.agree(peerPublic)
        }
        val t = MemoryTransport()
        val c = w.server.connect(TransportKind.TCP, t)!!.also { it.setChannel(Channel.CONTROL) }
        c.onMessage(Initiator(lying, w.rKey.publicKey, HandshakeMode.RESUME).clientHello())
        assertEquals(2, t.sent.size)
        c.onMessage(byteArrayOf(4) + ByteArray(32).also { Random(1).nextBytes(it) })
        assertTrue(t.closed)
        assertTrue(w.listener.log.isEmpty())
    }

    @Test
    fun `a replayed handshake does not authenticate`() {
        val key = w.pairedPhone()
        val p = w.phone(key)
        val hello = p.initiator.clientHello()
        p.send(hello)
        p.initiator.readServerHello(p.transport.sent.removeFirst())
        val fin = p.initiator.readServerFinished(p.transport.sent.removeFirst())
        p.send(fin.clientFinished)
        val record = fin.session.sealer(Channel.CONTROL).seal(Envelope.newBuilder().setRequestId(1).setPing(Ping.getDefaultInstance()).build().toByteArray())
        p.send(record)
        assertEquals(1, w.listener.sessions.size)

        val t = MemoryTransport()
        val c = w.server.connect(TransportKind.TCP, t)!!.also { it.setChannel(Channel.CONTROL) }
        c.onMessage(hello)
        assertEquals(2, t.sent.size)
        c.onMessage(fin.clientFinished)
        assertTrue(t.closed)
        assertEquals(1, w.listener.sessions.size)
        assertFalse(p.closed, "the replay must not disturb the real session")
    }

    @Test
    fun `records before ClientFinished are refused`() {
        val p = w.phone(w.pairedPhone())
        p.hello()
        p.send(p.seal(Envelope.newBuilder().setPing(Ping.getDefaultInstance()).build()))
        assertTrue(p.closed)
        assertTrue(w.listener.log.isEmpty())
    }

    // ------------------------------------------------------------ limits and timeouts

    @Test
    fun `messages above 1024 bytes are refused before authentication and accepted after`() {
        val key = w.pairedPhone()
        val p = w.phone(key)
        assertEquals(1024, p.connection!!.maxMessageSize)
        val fin = p.hello()!!
        assertEquals(1024, p.connection.maxMessageSize)
        p.send(fin)
        assertEquals(1 shl 20, p.connection.maxMessageSize)
        p.sendEnvelope { requestId = 1; sendSms = SendSms.newBuilder().setBody("a".repeat(200_000)).build() }
        assertEquals(1, w.listener.requests.size)

        val big = w.phone(key)
        big.send(ByteArray(1025))
        assertTrue(big.closed)
        val late = w.phone(key).also { it.hello() }
        late.send(ByteArray(1025))
        assertTrue(late.closed)
        p.send(ByteArray((1 shl 20) + 1))
        assertTrue(p.closed)
        assertEquals(3, w.listener.closes.count { it == CloseReason.PROTOCOL_VIOLATION })
    }

    @Test
    fun `at most three unauthenticated connections over all transports`() {
        val key = w.pairedPhone()
        val a = w.phone(key, kind = TransportKind.GATT)
        val b = w.phone(key, kind = TransportKind.TCP)
        val c = w.phone(key, kind = TransportKind.L2CAP, channel = Channel.AUDIO)
        val d = w.phone(key)
        assertNull(d.connection)
        assertTrue(d.closed)
        assertFalse(a.closed || b.closed || c.closed, "the older ones stay")
        // An answered ClientHello does not free a slot, authentication does.
        val fin = a.hello()!!
        assertNull(w.phone(key).connection)
        a.send(fin)
        assertEquals(2, w.server.pendingCount)
        assertNotNull(w.phone(key).connection)
        assertNull(w.phone(key).connection)
        b.connection!!.onTransportClosed()
        assertNotNull(w.phone(key).connection)
    }

    @Test
    fun `handshake must complete within ten seconds of connecting`() {
        val key = w.pairedPhone()
        val silent = w.phone(key)
        val noPreface = w.server.connect(TransportKind.TCP, MemoryTransport())!!
        val started = w.phone(key)
        assertEquals(10_000L, w.server.nextDelayMs())
        w.clock.ms += 9_999
        val fin = started.hello()!!
        w.server.poll()
        assertFalse(silent.closed || started.closed || noPreface.isClosed)
        w.clock.ms += 1
        started.send(fin) // before the poll: still too late
        assertTrue(started.closed)
        w.server.poll()
        assertTrue(silent.closed && noPreface.isClosed)
        assertEquals(List(3) { CloseReason.HANDSHAKE_TIMEOUT }, w.listener.closes)
        assertNull(w.server.nextDelayMs())
        val late = w.phone(key)
        w.clock.ms += 10_000
        late.send(late.initiator.clientHello())
        assertTrue(late.closed && late.transport.sent.isEmpty())
    }

    @Test
    fun `control sessions close after 45 idle seconds and any valid record keeps them`() {
        val p = w.connected(w.pairedPhone())
        w.clock.ms += 44_999
        w.server.poll()
        assertFalse(p.closed)
        p.sendEnvelope { requestId = 1; ping = Ping.newBuilder().setSentAtMs(5).build() }
        w.clock.ms += 44_999
        w.server.poll()
        assertFalse(p.closed)
        // Our own sending does not count.
        w.listener.sessions.single().send(Envelope.newBuilder().setSimList(SimList.getDefaultInstance()))
        w.clock.ms += 1
        w.server.poll()
        assertTrue(p.closed)
        assertEquals(listOf("open TCP", "active TCP", "close TCP IDLE_TIMEOUT", "active none"), w.listener.log)
        assertNull(w.server.activeSession(w.listener.sessions.single().peerStaticKey))
    }

    @Test
    fun `R pings every idle TCP session every 15 seconds, and never a GATT one`() {
        val (ip, other) = List(2) { w.connected(w.pairedPhone()) }
        val ble = w.connected(w.pairedPhone(), TransportKind.GATT)
        assertEquals(15_000L, w.server.nextDelayMs())
        w.clock.ms += 14_999
        w.server.poll()
        assertTrue(ip.transport.sent.isEmpty() && other.transport.sent.isEmpty())
        w.clock.ms += 1
        w.server.poll()
        val ids = listOf(ip, other).map { p ->
            val ping = p.receive()
            assertEquals(w.clock.ms, ping.ping.sentAtMs)
            assertEquals(Envelope.PayloadCase.PING, ping.payloadCase)
            assertTrue(ping.requestId != 0L && ping.inReplyTo == 0L)
            ping.requestId
        }
        w.server.poll()
        assertTrue(ip.transport.sent.isEmpty(), "once")
        val events = w.listener.log.size
        other.sendEnvelope { requestId = 1; inReplyTo = ids[1]; pong = Pong.getDefaultInstance() }
        assertEquals(events, w.listener.log.size, "a Pong is nobody's business")
        assertEquals(15_000L, w.server.nextDelayMs())
        w.clock.ms += 15_000
        w.server.poll()
        assertEquals(1, ip.transport.sent.size)
        assertEquals(1, other.transport.sent.size)
        w.clock.ms += 15_000
        w.server.poll()
        assertTrue(ip.closed, "45 s without an answer")
        assertEquals(1, ip.transport.sent.size, "and no Ping at the end")
        assertFalse(other.closed, "its Pong counted")
        assertEquals(2, other.transport.sent.size)
        assertTrue(ble.transport.sent.isEmpty() && !ble.closed)
    }

    @Test
    fun `a GATT session is never closed for silence and waits for nothing`() {
        val ble = w.connected(w.pairedPhone(), TransportKind.GATT)
        assertNull(w.server.nextDelayMs())
        repeat(100) {
            w.clock.ms += 600_000
            w.server.poll()
        }
        assertFalse(ble.closed)
        assertTrue(ble.transport.sent.isEmpty())
        ble.sendEnvelope { requestId = 1; ping = Ping.getDefaultInstance() }
        assertEquals(1, ble.receive().inReplyTo)
    }

    @Test
    fun `after a sleep a TCP session is pinged first and has 45 seconds of awake time`() {
        val p = w.connected(w.pairedPhone())
        w.clock.ms += 10_000
        w.server.poll()
        w.sleep(600_000)
        w.server.poll()
        assertFalse(p.closed)
        assertTrue(p.receive().hasPing())
        assertEquals(15_000L, w.server.nextDelayMs())
        w.clock.ms += 44_999
        w.server.poll()
        assertFalse(p.closed)
        w.clock.ms += 1
        w.server.poll()
        assertTrue(p.closed, "nothing came")
        assertEquals(CloseReason.IDLE_TIMEOUT, w.listener.closes.single())
    }

    @Test
    fun `short sleeps do not count and do not start TCP's limit anew`() {
        val p = w.connected(w.pairedPhone())
        repeat(44) {
            w.clock.ms += 1_000
            w.sleep(14_999)
            w.server.poll()
        }
        assertFalse(p.closed)
        w.clock.ms += 1_000
        w.server.poll()
        assertTrue(p.closed)
    }

    private val push = { Envelope.newBuilder().setSmsReceived(dev.simbridge.protocol.v1.SmsReceived.getDefaultInstance()) }

    @Test
    fun `a GATT session with a message that nobody confirms ends after 20 awake seconds`() {
        val ble = w.connected(w.pairedPhone(), TransportKind.GATT)
        val s = w.listener.sessions.single()
        var announced = 0
        w.server.onDeadlineAdded = { announced++ }
        assertNotNull(s.send(push()))
        assertEquals(1, announced)
        assertEquals(20_000L, w.server.nextDelayMs())
        w.sleep(3_600_000)
        w.server.poll()
        assertFalse(ble.closed, "time asleep is not time to answer in")
        assertEquals(20_000L, w.server.nextDelayMs())
        w.clock.ms += 19_999
        w.server.poll()
        assertFalse(ble.closed)
        w.clock.ms += 1
        w.server.poll()
        assertTrue(ble.closed)
        assertEquals(CloseReason.NO_ACK, w.listener.closes.single())
        assertEquals(0, w.awake.open)
        assertNull(w.server.nextDelayMs())
    }

    @Test
    fun `an Ack or an Error ends the wait, of its message only`() {
        val ble = w.connected(w.pairedPhone(), TransportKind.GATT)
        val s = w.listener.sessions.single()
        val first = s.send(push())!!
        w.clock.ms += 5_000
        val second = s.send(push())!!
        val third = s.send(push())!!
        assertEquals(3, w.awake.open)
        ble.sendEnvelope { requestId = 1; inReplyTo = first; ack = dev.simbridge.protocol.v1.Ack.getDefaultInstance() }
        assertEquals(20_000L, w.server.nextDelayMs())
        ble.sendEnvelope { requestId = 2; inReplyTo = third; error = dev.simbridge.protocol.v1.Error.getDefaultInstance() }
        ble.sendEnvelope { requestId = 3; ping = Ping.getDefaultInstance() }
        assertEquals(1, w.awake.open)
        w.clock.ms += 20_000
        w.server.poll()
        assertTrue(ble.closed, "other traffic does not replace the Ack of $second")
        assertEquals(0, w.awake.open)
    }

    @Test
    fun `only pushes that are always confirmed are waited for, and only on GATT`() {
        val key = w.pairedPhone()
        val ble = w.connected(key, TransportKind.GATT)
        val s = w.listener.sessions.single()
        for (e in listOf(
            Envelope.newBuilder().setSimList(SimList.getDefaultInstance()),
            Envelope.newBuilder().setCallState(dev.simbridge.protocol.v1.CallState.getDefaultInstance()),
            Envelope.newBuilder().setContactsPage(dev.simbridge.protocol.v1.ContactsPage.getDefaultInstance()),
            Envelope.newBuilder().setSharingState(dev.simbridge.protocol.v1.SharingState.getDefaultInstance()),
            Envelope.newBuilder().setRingState(dev.simbridge.protocol.v1.RingState.getDefaultInstance()),
            Envelope.newBuilder().setUssdState(dev.simbridge.protocol.v1.UssdState.getDefaultInstance()),
            Envelope.newBuilder().setCheckupReport(dev.simbridge.protocol.v1.CheckupReport.getDefaultInstance()),
            Envelope.newBuilder().setControlState(dev.simbridge.protocol.v1.ControlState.getDefaultInstance()),
            Envelope.newBuilder().setCallLogPage(dev.simbridge.protocol.v1.CallLogPage.getDefaultInstance()).setInReplyTo(4),
            Envelope.newBuilder().setFileOffer(dev.simbridge.protocol.v1.FileOffer.getDefaultInstance()),
            Envelope.newBuilder().setFileState(dev.simbridge.protocol.v1.FileState.getDefaultInstance()),
            Envelope.newBuilder().setFilePull(dev.simbridge.protocol.v1.FilePull.getDefaultInstance()),
            Envelope.newBuilder().setScheduledList(dev.simbridge.protocol.v1.ScheduledList.getDefaultInstance()),
            Envelope.newBuilder().setBlockState(dev.simbridge.protocol.v1.BlockState.getDefaultInstance()),
            Envelope.newBuilder().setMirrorChange(dev.simbridge.protocol.v1.MirrorChange.getDefaultInstance()),
            Envelope.newBuilder().setMmsPage(dev.simbridge.protocol.v1.MmsPage.getDefaultInstance()).setInReplyTo(4),
        )) s.send(e)
        assertNull(w.server.nextDelayMs())
        for (e in listOf(
            Envelope.newBuilder().setSmsStatus(dev.simbridge.protocol.v1.SmsStatus.getDefaultInstance()),
            Envelope.newBuilder().setCallLogPage(dev.simbridge.protocol.v1.CallLogPage.getDefaultInstance()),
            Envelope.newBuilder().setMmsPage(dev.simbridge.protocol.v1.MmsPage.getDefaultInstance()),
        )) {
            val id = s.send(e)!!
            assertEquals(20_000L, w.server.nextDelayMs())
            ble.sendEnvelope { requestId = 1; inReplyTo = id; ack = dev.simbridge.protocol.v1.Ack.getDefaultInstance() }
            assertNull(w.server.nextDelayMs())
        }
        val ip = w.connected(key)
        w.listener.sessions.last().send(push())
        w.clock.ms += 30_000
        ip.sendEnvelope { requestId = 1; ping = Ping.getDefaultInstance() }
        w.server.poll()
        assertFalse(ip.closed)
        assertEquals(1, w.awake.open, "but the CPU stays awake for it")
        ip.connection!!.onTransportClosed()
        assertEquals(0, w.awake.open)
    }

    @Test
    fun `a connection that the timer slept through does not keep a new one out`() {
        val key = w.pairedPhone()
        repeat(3) { w.phone(key, kind = TransportKind.GATT) }
        w.sleep(3_600_000) // not a single poll
        val p = w.connected(key, TransportKind.GATT)
        assertFalse(p.closed)
        assertEquals(List(3) { CloseReason.HANDSHAKE_TIMEOUT }, w.listener.closes)
    }

    @Test
    fun `the handshake limit and the pairing secret include sleep`() {
        val offer = w.secrets.open()
        val p = w.phone(SoftwareKeyAgreement.generate(), HandshakeMode.PAIR, offer.secret, TransportKind.GATT)
        val fin = p.hello()!!
        w.sleep(10_000)
        p.send(fin)
        assertTrue(p.closed)
        w.sleep(290_000)
        assertEquals(PairingSecrets.Ended.EXPIRED, w.secrets.endedBecause())
    }

    @Test
    fun `every hold is given back, whatever becomes of the connection`() {
        val key = w.pairedPhone()
        fun over(what: String, action: () -> Unit) {
            action()
            assertEquals(0, w.awake.open, what)
        }
        w.phone(key, kind = TransportKind.GATT).let { p ->
            assertEquals(1, w.awake.open, "a handshake is under way")
            over("lost in the handshake") { p.connection!!.onTransportClosed() }
        }
        w.phone(key).let { p -> over("rejected") { p.send(ByteArray(3)) } }
        w.phone(key).let { p ->
            over("too late") {
                w.sleep(10_000)
                w.server.poll()
            }
            assertTrue(p.closed)
        }
        val ble = w.connected(key, TransportKind.GATT)
        assertEquals(0, w.awake.open, "an idle session holds nothing")
        val s = w.listener.sessions.single()
        s.send(push())
        assertEquals(1, w.awake.open)
        over("replaced") { w.connected(key, TransportKind.GATT) }
        assertTrue(ble.closed)
        val second = w.listener.sessions.last()
        second.send(push())
        over("closed by us") { second.close() }
        assertNull(second.send(push()))
        assertEquals(0, w.awake.open, "a closed session takes none")
        val third = w.connected(key, TransportKind.GATT)
        third.transport.refuse = true
        over("the transport is full") { assertNull(w.listener.sessions.last().send(push())) }
        w.connected(key, TransportKind.GATT)
        w.listener.sessions.last().send(push())
        over("unpaired") { w.server.unpair(key.publicKey) }
        val fourth = w.pairedPhone()
        w.listener.onRequest = { error("a bug") }
        w.connected(fourth, TransportKind.GATT).let { p ->
            over("the listener fails") { p.sendEnvelope { requestId = 1; sendSms = SendSms.getDefaultInstance() } }
            over("a damaged record") { p.send(ByteArray(40)) }
        }
        w.connected(fourth, TransportKind.GATT)
        w.listener.sessions.last().send(push())
        over("stopped") { w.server.stop() }
        assertTrue(w.awake.holds.size > 20)
    }

    @Test
    fun `quiet in one direction is idle, traffic in both is not`() {
        val p = w.connected(w.pairedPhone())
        fun pings(): Int {
            w.server.poll()
            return List(p.transport.sent.size) { p.receive() }.count { it.hasPing() }
        }
        // I sends, R says nothing.
        w.clock.ms += 10_000
        p.sendEnvelope { requestId = 1; sendSms = SendSms.getDefaultInstance() }
        w.clock.ms += 5_000
        assertEquals(1, pings())
        // R sends, I says nothing for 15 s.
        w.clock.ms += 5_000
        w.listener.sessions.single().send(Envelope.newBuilder().setSimList(SimList.getDefaultInstance()))
        w.clock.ms += 10_000
        assertEquals(1, pings())
        // Both: I's Ping and R's Pong.
        repeat(4) {
            w.clock.ms += 10_000
            p.sendEnvelope { requestId = 2; ping = Ping.getDefaultInstance() }
            assertEquals(0, pings())
        }
        assertFalse(p.closed)
    }

    @Test
    fun `audio sessions are not pinged and have no idle time`() {
        val key = w.pairedPhone()
        val control = w.connected(key)
        val audio = w.connected(key, channel = Channel.AUDIO)
        repeat(8) {
            w.clock.ms += 10_000
            control.sendEnvelope { requestId = 1; ping = Ping.getDefaultInstance() }
            w.server.poll()
        }
        assertTrue(audio.transport.sent.isEmpty() && !audio.closed)
    }

    @Test
    fun `an invalid record does not refresh the idle timer, it closes`() {
        val p = w.connected(w.pairedPhone())
        p.send(ByteArray(40))
        assertTrue(p.closed)
        assertEquals(listOf("open TCP", "active TCP", "close TCP PROTOCOL_VIOLATION", "active none"), w.listener.log)
    }

    @Test
    fun `stop closes everything and refuses new connections`() {
        val key = w.pairedPhone()
        val p = w.connected(key)
        val half = w.phone(key)
        w.server.stop()
        assertTrue(p.closed && half.closed)
        assertNull(w.phone(key).connection)
    }

    // ------------------------------------------------------------ records and envelopes

    @Test
    fun `replayed, reordered, tampered and wrong-channel records close the session`() {
        val bad = listOf<(Phone) -> Unit>(
            { p -> val r = p.seal(ping(1)); p.send(r); p.send(r) },
            { p -> p.seal(ping(1)); p.send(p.seal(ping(2))) },
            { p -> p.send(p.seal(ping(1)).flip(20)) },
            { p -> p.send(p.seal(ping(1)).also { it[0] = 0x20 }) },
            { p -> p.send(p.session.sealer(Channel.AUDIO).seal(ByteArray(40))) },
            { p -> p.send(p.session.sealer(Channel.CONTROL).seal(byteArrayOf(-1, -1, -1))) }, // not protobuf
        )
        for (b in bad) {
            val world = World()
            val p = world.connected(world.pairedPhone())
            b(p)
            assertTrue(p.closed)
            assertEquals(CloseReason.PROTOCOL_VIOLATION, world.listener.closes.single())
            assertTrue(world.listener.requests.isEmpty())
            p.send(p.seal(ping(9))) // ignored after close
            assertEquals(4, world.listener.log.size)
        }
    }

    private fun ping(id: Long) = Envelope.newBuilder().setRequestId(id).setPing(Ping.newBuilder().setSentAtMs(id)).build()

    @Test
    fun `ping is answered by the engine`() {
        val p = w.connected(w.pairedPhone())
        p.sendEnvelope { requestId = 12; ping = Ping.newBuilder().setSentAtMs(777).build() }
        val pong = p.receive()
        assertEquals(12, pong.inReplyTo)
        assertEquals(777, pong.pong.pingSentAtMs)
        assertTrue(w.listener.requests.isEmpty())
    }

    @Test
    fun `unknown payload kinds and fields are ignored, responses are separated from requests`() {
        val p = w.connected(w.pairedPhone())
        // Envelope { request_id = 5; field 99 (unknown) = "x" }
        p.send(p.session.sealer(Channel.CONTROL).seal(byteArrayOf(0x08, 5, 0x9a.toByte(), 0x06, 1, 'x'.code.toByte())))
        p.sendEnvelope { requestId = 1; pong = Pong.getDefaultInstance() }
        assertFalse(p.closed)
        assertEquals(2, w.listener.log.size)
        p.sendEnvelope { requestId = 2; inReplyTo = 1; ack = Ack.getDefaultInstance() }
        p.sendEnvelope { requestId = 3; error = ProtoError.getDefaultInstance() }
        p.sendEnvelope { requestId = 4; inReplyTo = 9; simList = SimList.getDefaultInstance() }
        assertEquals(listOf("response ACK", "response ERROR", "response SIM_LIST"), w.listener.log.drop(2))
        assertTrue(p.transport.sent.isEmpty(), "responses are never answered")
    }

    @Test
    fun `router answers unsupported, invalid and failing requests`() {
        val router = EnvelopeRouter(
            mapOf(
                Envelope.PayloadCase.SEND_SMS to { r -> r.ack() },
                Envelope.PayloadCase.MARK_THREAD_READ to { _ -> error("secret +15551234567") },
            ),
        )
        w.listener.onRequest = router::route
        val p = w.connected(w.pairedPhone())
        p.sendEnvelope { requestId = 1; sendSms = SendSms.getDefaultInstance() }
        assertEquals(Envelope.PayloadCase.ACK, p.receive().payloadCase)
        p.sendEnvelope { requestId = 2; callState = CallState.getDefaultInstance() }
        p.receive().let { assertEquals(2, it.inReplyTo); assertEquals(ProtoError.Code.UNSUPPORTED, it.error.code) }
        p.sendEnvelope { requestId = 3; markThreadRead = dev.simbridge.protocol.v1.MarkThreadRead.getDefaultInstance() }
        p.receive().let {
            assertEquals(ProtoError.Code.INTERNAL, it.error.code)
            assertEquals("", it.error.detail, "no user data in errors")
        }
        assertFalse(p.closed)
    }

    @Test
    fun `request_id 0 is invalid for every kind except replies, and an Error is never answered`() {
        val p = w.connected(w.pairedPhone())
        p.send(p.session.sealer(Channel.CONTROL).seal(ByteArray(0))) // a valid Envelope with nothing in it
        p.sendEnvelope { sendSms = SendSms.getDefaultInstance() }
        p.sendEnvelope { ping = Ping.getDefaultInstance() }
        p.sendEnvelope { ack = Ack.getDefaultInstance() }
        p.sendEnvelope { unpair = Unpair.getDefaultInstance() }
        repeat(5) {
            p.receive().let { e ->
                assertEquals(ProtoError.Code.INVALID_ARGUMENT, e.error.code)
                assertEquals(0, e.inReplyTo)
                assertTrue(e.requestId != 0L)
            }
        }
        p.sendEnvelope { error = ProtoError.getDefaultInstance() }
        assertTrue(p.transport.sent.isEmpty())
        assertEquals(2, w.listener.log.size, "none of them was acted upon")
        p.sendEnvelope { inReplyTo = 1; ack = Ack.getDefaultInstance() }
        assertEquals("response ACK", w.listener.log.last())
        assertTrue(p.transport.sent.isEmpty() && !p.closed)
    }

    @Test
    fun `an envelope too large for one record is refused without closing`() {
        val p = w.connected(w.pairedPhone())
        val s = w.listener.sessions.single()
        assertNull(s.send(Envelope.newBuilder().setSendSms(SendSms.newBuilder().setBody("a".repeat(1 shl 20)))))
        assertTrue(s.isOpen)
        assertNotNull(s.send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())))
        p.receive()
    }

    @Test
    fun `a peer that does not read is dropped`() {
        val p = w.connected(w.pairedPhone())
        p.transport.refuse = true
        assertNull(w.listener.sessions.single().send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())))
        assertTrue(p.closed)
        assertEquals(CloseReason.OVERFLOW, w.listener.closes.single())
        assertNull(w.listener.sessions.single().send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())))
    }

    @Test
    fun `a peer that floods a stuck listener is dropped`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val listener = RecordingListener().apply { onRequest = { entered.countDown(); release.await() } }
        val paired = MemoryPairedKeys()
        val world = World()
        val server = LinkServer(world.rKey, paired, world.secrets, world.clock, listener, LinkLimits(maxQueuedEvents = 10), pool)
        val key = SoftwareKeyAgreement.generate().also { paired.add(it.publicKey) }
        val t = MemoryTransport()
        val c = server.connect(TransportKind.TCP, t)!!.also { it.setChannel(Channel.CONTROL) }
        val i = Initiator(key, world.rKey.publicKey, HandshakeMode.RESUME)
        c.onMessage(i.clientHello())
        i.readServerHello(t.sent.removeFirst())
        val fin = i.readServerFinished(t.sent.removeFirst())
        c.onMessage(fin.clientFinished)
        val sealer = fin.session.sealer(Channel.CONTROL)
        val request = { id: Long -> sealer.seal(Envelope.newBuilder().setRequestId(id).setSendSms(SendSms.getDefaultInstance()).build().toByteArray()) }
        c.onMessage(request(1))
        assertTrue(entered.await(30, TimeUnit.SECONDS)) // stuck before the flood starts
        repeat(10) { c.onMessage(request(2L + it)) }
        assertFalse(t.closed, "ten may wait")
        c.onMessage(request(12))
        assertTrue(t.closed)
        release.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(1, listener.requests.size, "queued requests of a closed session are not delivered")
        assertEquals(listOf(CloseReason.OVERFLOW), listener.closes)
    }

    @Test
    fun `an exception in the listener does not stop the link`() {
        w.listener.onRequest = { error("bug") }
        val p = w.connected(w.pairedPhone())
        p.sendEnvelope { requestId = 1; sendSms = SendSms.getDefaultInstance() }
        p.sendEnvelope { requestId = 2; sendSms = SendSms.getDefaultInstance() }
        assertEquals(2, w.listener.requests.size)
        assertFalse(p.closed)
    }

    // ------------------------------------------------------------ session rules

    @Test
    fun `a newer session replaces the older of its kind only after its ClientFinished`() {
        for (kind in listOf(TransportKind.GATT, TransportKind.TCP)) {
            val w = World()
            val key = w.pairedPhone()
            val old = w.connected(key, kind)
            val fresh = w.phone(key, kind = kind)
            val fin = fresh.hello()!!
            assertFalse(old.closed, "not on ClientHello")
            old.sendEnvelope { requestId = 1; ping = Ping.getDefaultInstance() }
            old.receive()

            val bad = w.phone(key, kind = kind)
            bad.send(bad.hello()!!.flip(1))
            assertTrue(bad.closed)
            assertFalse(old.closed, "not on a failed ClientFinished")

            fresh.send(fin)
            assertTrue(old.closed)
            assertFalse(fresh.closed)
            assertEquals(listOf("open $kind", "active $kind", "close $kind REPLACED", "open $kind", "active $kind"), w.listener.log)
            assertEquals(1, w.server.controlSessions().size)
            // The end of the old transport must not unregister the new session.
            old.connection!!.onTransportClosed()
            assertTrue(w.server.activeSession(key.publicKey)!!.isOpen)
            assertFalse(w.listener.sessions.first().isOpen)
            assertNull(w.listener.sessions.first().send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())))
        }
    }

    @Test
    fun `BLE and IP are open together, IP is active, BLE takes over`() {
        val key = w.pairedPhone()
        val ble = w.connected(key, TransportKind.GATT)
        assertEquals(TransportKind.GATT, w.server.activeSession(key.publicKey)!!.kind)
        val ip = w.connected(key, TransportKind.TCP)
        assertFalse(ble.closed || ip.closed)
        assertEquals(2, w.server.controlSessions().size)
        assertEquals(TransportKind.TCP, w.server.activeSession(key.publicKey)!!.kind)

        // A second BLE session replaces BLE only and does not change the active one.
        val ble2 = w.connected(key, TransportKind.GATT)
        assertTrue(ble.closed)
        assertFalse(ip.closed || ble2.closed)
        assertEquals(listOf(TransportKind.GATT, TransportKind.TCP), w.listener.actives.toList())

        // A second IP session is a new active session.
        val ip2 = w.connected(key, TransportKind.TCP)
        assertTrue(ip.closed)
        assertEquals(listOf(TransportKind.GATT, TransportKind.TCP, TransportKind.TCP), w.listener.actives.toList())

        ip2.connection!!.onTransportClosed()
        assertFalse(ble2.closed)
        assertEquals(TransportKind.GATT, w.server.activeSession(key.publicKey)!!.kind)
        assertEquals(listOf("close TCP PEER_CLOSED", "active GATT"), w.listener.log.takeLast(2))
        ble2.connection!!.onTransportClosed()
        assertNull(w.server.activeSession(key.publicKey))
        assertEquals(listOf("close GATT PEER_CLOSED", "active none"), w.listener.log.takeLast(2))
    }

    @Test
    fun `BLE authenticating after IP does not become active`() {
        val key = w.pairedPhone()
        w.connected(key, TransportKind.TCP)
        val ble = w.connected(key, TransportKind.GATT)
        assertEquals(listOf<TransportKind?>(TransportKind.TCP), w.listener.actives.toList())
        ble.connection!!.onTransportClosed()
        assertEquals(1, w.listener.actives.size)
    }

    @Test
    fun `replies go on the session of the request and both sessions answer pings and time out separately`() {
        val key = w.pairedPhone()
        val ble = w.connected(key, TransportKind.GATT)
        val ip = w.connected(key, TransportKind.TCP)
        w.listener.onRequest = { it.ack() }
        ble.sendEnvelope { requestId = 5; sendSms = SendSms.getDefaultInstance() }
        assertTrue(ip.transport.sent.isEmpty())
        val reply = ble.receive()
        assertEquals(5, reply.inReplyTo)
        assertTrue(reply.requestId != 0L, "replies carry their own request_id")
        ble.sendEnvelope { requestId = 6; ping = Ping.getDefaultInstance() }
        assertEquals(6, ble.receive().inReplyTo)
        w.clock.ms += 30_000
        ip.sendEnvelope { requestId = 7; ping = Ping.getDefaultInstance() }
        assertEquals(7, ip.receive().inReplyTo)
        w.clock.ms += 15_000
        w.server.poll()
        assertFalse(ble.closed || ip.closed)
        w.clock.ms += 30_000
        ble.sendEnvelope { requestId = 8; ping = Ping.getDefaultInstance() }
        w.server.poll()
        assertTrue(ip.closed, "traffic on BLE does not keep IP alive")
        assertFalse(ble.closed)
    }

    @Test
    fun `different phones have separate active sessions`() {
        val a = w.pairedPhone()
        val b = w.pairedPhone()
        w.connected(a, TransportKind.TCP)
        w.connected(b, TransportKind.GATT)
        assertEquals(TransportKind.TCP, w.server.activeSession(a.publicKey)!!.kind)
        assertEquals(TransportKind.GATT, w.server.activeSession(b.publicKey)!!.kind)
    }

    @Test
    fun `sessions of different phones coexist`() {
        val a = w.connected(w.pairedPhone())
        val b = w.connected(w.pairedPhone())
        assertFalse(a.closed || b.closed)
        assertEquals(2, w.server.controlSessions().size)
    }

    @Test
    fun `audio needs an authenticated control session of the same phone`() {
        val key = w.pairedPhone()
        val other = w.connected(w.pairedPhone())
        val none = w.connected(key, channel = Channel.AUDIO)
        assertTrue(none.closed)
        assertEquals(CloseReason.AUDIO_WITHOUT_CONTROL, w.listener.closes.single())
        val halfControl = w.phone(key).also { it.hello() }
        assertTrue(w.connected(key, channel = Channel.AUDIO).closed, "an unfinished control handshake is not enough")
        halfControl.connection!!.onTransportClosed()

        val control = w.connected(key)
        val audio = w.connected(key, TransportKind.L2CAP, Channel.AUDIO)
        assertFalse(audio.closed || control.closed || other.closed)
        audio.send(audio.session.sealer(Channel.AUDIO).seal(byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(1, 2, 3), w.listener.audioFrames.single())
        assertTrue(w.listener.audioSessions.single().send(byteArrayOf(9)))
        assertArrayEquals(byteArrayOf(9), audio.session.opener(Channel.AUDIO).open(audio.transport.sent.removeFirst()))
        // A control record on the audio connection.
        audio.send(audio.seal(ping(1)))
        assertTrue(audio.closed)
        assertFalse(control.closed)
        assertNotNull(w.server.activeSession(key.publicKey), "closing audio must not unregister the control session")
        assertFalse(w.connected(key, channel = Channel.AUDIO).closed)
    }

    @Test
    fun `the preface only selects the keys - a swapped preface fails`() {
        val key = w.pairedPhone()
        w.connected(key)
        val swapped = w.connected(key, channel = Channel.AUDIO) // I meant control
        swapped.send(swapped.seal(ping(1)))
        assertTrue(swapped.closed)
    }

    @Test
    fun `audio survives a replacement and ends with the last control session of either kind`() {
        for (first in listOf(TransportKind.GATT, TransportKind.TCP)) {
            val w = World()
            val key = w.pairedPhone()
            val second = if (first == TransportKind.GATT) TransportKind.TCP else TransportKind.GATT
            w.connected(key, first)
            val audio = w.connected(key, TransportKind.L2CAP, Channel.AUDIO)
            val replacement = w.connected(key, first)
            assertFalse(audio.closed)
            val other = w.connected(key, second)
            replacement.connection!!.onTransportClosed()
            assertFalse(audio.closed, "the other kind is still there")
            other.connection!!.onTransportClosed()
            assertTrue(audio.closed)
            assertTrue("audio close AUDIO_WITHOUT_CONTROL" in w.listener.log)
        }
    }

    @Test
    fun `audio is accepted with only a BLE control session and of another transport`() {
        val key = w.pairedPhone()
        w.connected(key, TransportKind.GATT)
        assertFalse(w.connected(key, TransportKind.TCP, Channel.AUDIO).closed)
    }

    @Test
    fun `a newer audio connection replaces the older`() {
        val key = w.pairedPhone()
        w.connected(key)
        val a = w.connected(key, channel = Channel.AUDIO)
        val b = w.connected(key, channel = Channel.AUDIO)
        assertTrue(a.closed)
        assertFalse(b.closed)
        // Audio and control both on TCP: the end of audio must not unregister control.
        b.connection!!.onTransportClosed()
        assertNotNull(w.server.activeSession(key.publicKey))
        assertEquals(1, w.server.controlSessions().size)
    }

    @Test
    fun `one audio connection on each way, and both end with the last control session`() {
        val key = w.pairedPhone()
        val control = w.connected(key, TransportKind.GATT)
        val a = w.connected(key, channel = Channel.AUDIO)
        val b = w.connected(key, TransportKind.L2CAP, Channel.AUDIO)
        assertFalse(a.closed || b.closed)
        assertTrue(w.listener.audioSessions.all { it.send(byteArrayOf(9)) })
        val c = w.connected(key, TransportKind.L2CAP, Channel.AUDIO)
        assertTrue(b.closed && !a.closed && !c.closed)
        a.connection!!.onTransportClosed()
        assertFalse(c.closed)
        val d = w.connected(key, channel = Channel.AUDIO)
        control.connection!!.onTransportClosed()
        assertTrue(c.closed && d.closed)
        assertEquals(2, w.listener.log.count { it == "audio close AUDIO_WITHOUT_CONTROL" })
    }

    @Test
    fun `a Ping with use makes its session the active one, until it ends`() {
        val key = w.pairedPhone()
        val ble = w.connected(key, TransportKind.GATT)
        val ip = w.connected(key)
        fun active() = w.server.activeSession(key.publicKey)?.kind
        fun use(p: Phone, on: Boolean = true) = p.sendEnvelope { setRequestId(9).ping = Ping.newBuilder().setUse(on).build() }
        assertEquals(TransportKind.TCP, active())
        use(ble, false)
        assertEquals(TransportKind.TCP, active())
        use(ble)
        assertEquals(TransportKind.GATT, active())
        assertEquals(LinkFeatures.ALL, ble.receive().pong.features)
        use(ip)
        assertEquals(TransportKind.TCP, active())
        use(ble)
        val again = w.connected(key)
        assertEquals(TransportKind.GATT, active(), "a new session of the other kind changes nothing")
        ble.connection!!.onTransportClosed()
        assertEquals(TransportKind.TCP, active())
        w.connected(key, TransportKind.GATT)
        assertEquals(TransportKind.TCP, active(), "a new session is like any other")
        assertFalse(again.closed)
    }

    @Test
    fun `unpairing closes sessions and defeats handshakes in progress`() {
        val key = w.pairedPhone()
        val control = w.connected(key)
        val ble = w.connected(key, TransportKind.GATT)
        val audio = w.connected(key, channel = Channel.AUDIO)
        val half = w.phone(key)
        val fin = half.hello()!!
        w.server.unpair(key.publicKey)
        assertTrue(ble.closed && audio.closed && !w.listener.sessions.any { it.isOpen })
        control.connection!!.onTransportClosed()
        half.send(fin)
        assertTrue(half.closed)
        assertNull(w.phone(key).hello())
        assertNull(w.server.activeSession(key.publicKey))
        assertFalse(w.paired.isPaired(key.publicKey))
    }

    @Test
    fun `unpairing tells the phone on the active session and keeps only that transport for a moment`() {
        val key = w.pairedPhone()
        val ip = w.connected(key)
        val ble = w.connected(key, TransportKind.GATT)
        val audio = w.connected(key, channel = Channel.AUDIO)
        w.server.unpair(key.publicKey)
        assertTrue(ble.closed && audio.closed)
        assertFalse(ip.closed)
        assertTrue(ble.transport.sent.isEmpty())
        val e = ip.receive()
        assertEquals(Envelope.PayloadCase.UNPAIR, e.payloadCase)
        assertTrue(e.requestId != 0L && e.inReplyTo == 0L)
        // For everyone else the session is over.
        assertTrue(w.server.controlSessions().isEmpty() && !w.listener.sessions[0].isOpen)
        assertNull(w.server.activeSession(key.publicKey))
        assertEquals(3, w.listener.log.count { it.endsWith("UNPAIRED") })
        assertNull(w.listener.sessions[0].send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())))
        ip.sendEnvelope { requestId = 1; sendSms = SendSms.newBuilder().setBody("x".repeat(5000)).build() }
        assertTrue(w.listener.requests.isEmpty() && ip.transport.sent.isEmpty())
        assertFalse(ip.closed, "what is still on its way must not cost the Unpair")
        assertEquals(2_000L, w.server.nextDelayMs())
        w.clock.ms += 1_999
        w.server.poll()
        assertFalse(ip.closed)
        w.clock.ms += 1
        w.server.poll()
        assertTrue(ip.closed)
        assertNull(w.server.nextDelayMs())
        assertFalse("unpaired" in w.listener.log, "the caller knows")
    }

    @Test
    fun `a phone that closes after our Unpair frees the transport at once, and stop does too`() {
        val key = w.pairedPhone()
        val p = w.connected(key)
        w.server.unpair(key.publicKey)
        p.connection!!.onTransportClosed()
        assertTrue(p.closed)
        assertNull(w.server.nextDelayMs())
        val other = w.pairedPhone()
        val q = w.connected(other)
        w.server.unpair(other.publicKey)
        w.server.stop()
        assertTrue(q.closed)
        assertNull(w.server.nextDelayMs())
    }

    @Test
    fun `unpairing a phone whose connection is stuck closes it`() {
        val key = w.pairedPhone()
        val p = w.connected(key)
        p.transport.refuse = true
        w.server.unpair(key.publicKey)
        assertTrue(p.closed)
        assertNull(w.server.nextDelayMs())
        w.server.unpair(SoftwareKeyAgreement.generate().publicKey) // not connected: nothing to tell
    }

    @Test
    fun `an Unpair from the phone deletes its key and closes all of its sessions`() {
        val key = w.pairedPhone()
        val bystander = w.connected(w.pairedPhone())
        val ip = w.connected(key)
        val ble = w.connected(key, TransportKind.GATT)
        val audio = w.connected(key, channel = Channel.AUDIO)
        val half = w.phone(key)
        val fin = half.hello()!!
        ble.sendEnvelope { requestId = 1; inReplyTo = 5; unpair = Unpair.getDefaultInstance() } // a reply to nothing
        assertTrue(w.paired.isPaired(key.publicKey))
        ble.sendEnvelope { requestId = 2; unpair = Unpair.getDefaultInstance() }
        assertFalse(w.paired.isPaired(key.publicKey))
        assertTrue(ip.closed && ble.closed && audio.closed)
        assertTrue(ip.transport.sent.isEmpty() && ble.transport.sent.isEmpty(), "no Unpair back")
        assertEquals(3, w.listener.log.count { it.endsWith("UNPAIRED") })
        assertEquals("unpaired", w.listener.log.last())
        half.send(fin)
        assertTrue(half.closed)
        assertNull(w.phone(key).hello())
        assertFalse(bystander.closed)
        assertTrue(w.server.activeSession(bystander.let { w.listener.sessions[0].peerStaticKey })!!.isOpen)
    }

    @Test
    fun `an Unpair from the phone ends the sessions even if the store fails`() {
        val key = w.pairedPhone()
        val p = w.connected(key)
        w.paired.failRemove = true
        p.sendEnvelope { requestId = 1; unpair = Unpair.getDefaultInstance() }
        assertTrue(p.closed)
        assertEquals("unpaired", w.listener.log.last())
    }

    @Test
    fun `unpairing ends the session even if the store fails`() {
        val key = w.pairedPhone()
        val control = w.connected(key)
        w.paired.failRemove = true
        assertThrows(java.io.IOException::class.java) { w.server.unpair(key.publicKey) }
        assertFalse(w.listener.sessions.single().isOpen)
        assertEquals(Envelope.PayloadCase.UNPAIR, control.receive().payloadCase)
    }

    @Test
    fun `listener may close sessions and send from its callbacks`() {
        w.listener.onRequest = { it.session.close() }
        val p = w.connected(w.pairedPhone())
        p.sendEnvelope { requestId = 1; sendSms = SendSms.getDefaultInstance() }
        assertTrue(p.closed)
        assertEquals(listOf("close TCP LOCAL_CLOSE", "active none"), w.listener.log.takeLast(2))
    }

    // ------------------------------------------------------------ fuzz and concurrency

    @Test
    fun `random pre-auth messages never authenticate, leak a slot or escape`() {
        val rnd = Random(7)
        val key = w.pairedPhone()
        w.secrets.open()
        repeat(500) {
            val p = if (rnd.nextBoolean()) w.phone(key) else w.phone(key, HandshakeMode.PAIR, ByteArray(16))
            val hello = p.initiator.clientHello()
            repeat(1 + rnd.nextInt(3)) {
                val m = when (rnd.nextInt(4)) {
                    0 -> ByteArray(rnd.nextInt(200)).also(rnd::nextBytes)
                    1 -> hello.flip(rnd.nextInt(hello.size))
                    2 -> hello
                    else -> byteArrayOf(4) + ByteArray(32).also(rnd::nextBytes)
                }
                p.send(m)
            }
            p.connection!!.onTransportClosed()
        }
        assertEquals(0, w.server.pendingCount)
        assertTrue(w.listener.log.isEmpty())
        assertEquals(1, w.paired.keys.size)
    }

    @Test
    fun `concurrent sends keep record counters in transmission order`() {
        val p = w.connected(w.pairedPhone())
        val s = w.listener.sessions.single()
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) { pool.execute { repeat(100) { s.send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())) } } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS))
        val ids = List(800) { p.receive().requestId }
        assertEquals(800, ids.toSet().size)
    }

    @Test
    fun `concurrent reconnects leave at most one session and no pending connection`() {
        val limits = LinkLimits(maxUnauthenticated = 64)
        val world = World(limits)
        val key = world.pairedPhone()
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) {
            pool.execute {
                repeat(10) {
                    val p = world.connected(key)
                    if (it % 3 == 0) p.connection!!.onTransportClosed()
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(0, world.server.pendingCount)
        val opens = world.listener.log.count { it.startsWith("open") }
        val closes = world.listener.log.count { it.startsWith("close") }
        assertEquals(80, opens)
        assertEquals(world.server.controlSessions().size, opens - closes)
        assertTrue(world.server.controlSessions().size <= 1)
    }
}
