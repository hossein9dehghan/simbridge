package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Ping
import dev.simbridge.protocol.v1.SendSms
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/** The whole responder over real TCP sockets, with the Kotlin Initiator as the iPhone. */
@Timeout(60)
class LoopbackTest {
    private val clock = LinkClock { System.nanoTime() / 1_000_000 }
    private val rKey = SoftwareKeyAgreement.generate()
    private val paired = MemoryPairedKeys()
    private val secrets = PairingSecrets(clock)
    private val listener = RecordingListener()
    private val events = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val server = LinkServer(
        rKey, paired, secrets, clock, listener,
        LinkLimits(handshakeTimeoutMs = 1_000, idleTimeoutMs = 2_500), events,
    )
    private val timer = LinkTimer(server, scheduler)
    private val listening = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    init {
        Thread {
            try {
                while (true) {
                    val s = listening.accept()
                    StreamLink.open(server, TransportKind.TCP, s.getInputStream(), s.getOutputStream()) { s.close() }
                }
            } catch (_: IOException) {
            }
        }.apply { isDaemon = true }.start()
    }

    @AfterEach
    fun tearDown() {
        listening.close()
        timer.close()
        server.stop()
        scheduler.shutdownNow()
        events.shutdownNow()
    }

    private inner class Remote(preface: ByteArray = byteArrayOf(Preface.CONTROL)) : AutoCloseable {
        val socket = Socket(InetAddress.getLoopbackAddress(), listening.localPort).apply { soTimeout = 10_000 }
        private val input = socket.getInputStream().buffered()
        private val output = socket.getOutputStream()
        lateinit var session: Session

        init {
            output.write(preface)
        }

        fun raw(bytes: ByteArray) = output.run { write(bytes); flush() }
        fun send(message: ByteArray) = Framing.write(output, message)
        fun receive(): ByteArray? = try {
            Framing.read(input)
        } catch (_: java.net.SocketException) {
            null
        }

        fun handshake(key: SoftwareKeyAgreement, mode: HandshakeMode = HandshakeMode.RESUME, secret: ByteArray? = null): ByteArray {
            val i = Initiator(key, rKey.publicKey, mode, secret)
            send(i.clientHello())
            i.readServerHello(receive()!!)
            val fin = i.readServerFinished(receive()!!)
            session = fin.session
            return fin.clientFinished
        }

        fun connect(key: SoftwareKeyAgreement) = apply { send(handshake(key)) }
        fun seal(e: Envelope) = session.sealer(Channel.CONTROL).seal(e.toByteArray())
        fun open() = Envelope.parseFrom(session.opener(Channel.CONTROL).open(receive()!!))
        override fun close() = socket.close()
    }

    private fun ping(id: Long) = Envelope.newBuilder().setRequestId(id).setPing(Ping.newBuilder().setSentAtMs(id)).build()

    private fun newKey() = SoftwareKeyAgreement.generate()

    private fun pairedKey() = newKey().also { paired.add(it.publicKey) }

    @Test
    fun `pair, resume, ping, request and large records`() {
        val key = newKey()
        val offer = secrets.open()
        Remote().use { r ->
            r.send(r.handshake(key, HandshakeMode.PAIR, offer.secret))
            r.send(r.seal(ping(3)))
            assertEquals(3, r.open().pong.pingSentAtMs)
        }
        eventually("close") { listener.closes.contains(CloseReason.PEER_CLOSED) }
        Remote().use { r ->
            // ClientFinished and a record above the pre-auth limit in one segment.
            val fin = r.handshake(key)
            val big = r.seal(Envelope.newBuilder().setRequestId(1).setSendSms(SendSms.newBuilder().setBody("s".repeat(300_000))).build())
            listener.onRequest = { it.ack() }
            r.raw(Framing.encode(fin) + Framing.encode(big))
            assertEquals(1, r.open().inReplyTo)
            assertEquals(300_000, listener.requests.single().envelope.sendSms.body.length)
        }
        assertEquals("paired", listener.log.first())
    }

    @Test
    fun `unknown key gets EOF and not a single byte`() {
        Remote().use { r ->
            r.send(Initiator(newKey(), rKey.publicKey, HandshakeMode.RESUME).clientHello())
            assertNull(r.receive())
        }
    }

    @Test
    fun `bad preface, oversize and empty frames are closed`() {
        val cases = listOf<(Remote) -> Unit>(
            { it.raw(byteArrayOf(0, 0, 4, 1)) }, { it.raw(byteArrayOf(0, 0, 0, 0)) }, { it.raw(byteArrayOf(-1, -1, -1, -1)) },
        )
        for (c in cases) Remote().use { r ->
            c(r)
            assertNull(r.receive())
        }
        Remote(byteArrayOf(0x42)).use { assertNull(it.receive()) }
        eventually { listener.closes.size == 4 }
        assertTrue(listener.closes.all { it == CloseReason.PROTOCOL_VIOLATION })
    }

    @Test
    fun `fourth unauthenticated connection is closed at once and slots come back`() {
        val open = List(3) { Remote() }
        eventually { server.pendingCount == 3 }
        Remote().use { r ->
            val start = System.nanoTime()
            assertNull(r.receive())
            assertTrue(System.nanoTime() - start < 900_000_000, "closed before any timeout")
        }
        open[0].close()
        eventually { server.pendingCount == 2 }
        Remote().use { it.connect(pairedKey()); eventually { listener.sessions.size == 1 } }
        open.forEach { it.close() }
    }

    @Test
    fun `slow handshake is closed by the timer, even while trickling bytes`() {
        Remote().use { silent ->
            Remote(byteArrayOf()).use { noPreface ->
                val start = System.nanoTime()
                assertNull(silent.receive())
                assertNull(noPreface.receive())
                assertTrue((System.nanoTime() - start) / 1_000_000 in 500..5_000)
            }
        }
        Remote().use { r ->
            val hello = Framing.encode(Initiator(pairedKey(), rKey.publicKey, HandshakeMode.RESUME).clientHello())
            try {
                for (b in hello) {
                    r.raw(byteArrayOf(b))
                    Thread.sleep(20)
                }
            } catch (_: IOException) {
            }
            assertNull(r.receive())
        }
        assertTrue(listener.closes.all { it == CloseReason.HANDSHAKE_TIMEOUT })
    }

    @Test
    fun `idle session is closed, pings keep it alive`() {
        val start = System.nanoTime()
        Remote().use { r ->
            r.connect(pairedKey())
            repeat(5) {
                Thread.sleep(700)
                r.send(r.seal(ping(it + 1L)))
                r.open()
            }
            assertNull(r.receive())
            assertTrue((System.nanoTime() - start) / 1_000_000 >= 5 * 700 + 2_000)
        }
        eventually { listener.closes.contains(CloseReason.IDLE_TIMEOUT) }
    }

    @Test
    fun `replacement closes the older socket`() {
        val key = pairedKey()
        Remote().use { a ->
            a.connect(key)
            a.send(a.seal(ping(1)))
            a.open()
            Remote().use { b ->
                val fin = b.handshake(key)
                a.send(a.seal(ping(2)))
                a.open() // still alive
                b.send(fin)
                assertNull(a.receive())
                b.send(b.seal(ping(1)))
                b.open()
            }
        }
    }

    @Test
    fun `audio without control is closed, with control it works`() {
        val key = pairedKey()
        Remote(byteArrayOf(Preface.AUDIO)).use { a ->
            a.connect(key)
            assertNull(a.receive())
        }
        Remote().use { c ->
            c.connect(key)
            eventually { listener.sessions.size == 1 }
            Remote(byteArrayOf(Preface.AUDIO)).use { a ->
                a.connect(key)
                a.send(a.session.sealer(Channel.AUDIO).seal(ByteArray(40) { 7 }))
                eventually { listener.audioFrames.size == 1 }
                assertTrue(listener.audioSessions.single().send(byteArrayOf(1, 2)))
                assertArrayEquals(byteArrayOf(1, 2), a.session.opener(Channel.AUDIO).open(a.receive()!!))
            }
        }
    }

    @Test
    fun `replayed record closes the socket`() {
        Remote().use { r ->
            r.connect(pairedKey())
            val rec = r.seal(ping(1))
            r.send(rec)
            r.open()
            r.send(rec)
            assertNull(r.receive())
        }
    }

    @Test
    fun `a peer that never reads is dropped instead of filling memory`() {
        Remote().use { r ->
            r.connect(pairedKey())
            eventually { listener.sessions.size == 1 }
            val s = listener.sessions.single()
            val big = Envelope.newBuilder().setSendSms(SendSms.newBuilder().setBody("s".repeat(900_000)))
            var n = 0
            while (s.send(big) != null) assertTrue(++n < 40) { "the queue is not bounded" }
            assertFalse(s.isOpen)
            eventually { listener.closes.isNotEmpty() }
            assertEquals(listOf(CloseReason.OVERFLOW), listener.closes.toList())
            assertNull(s.send(Envelope.newBuilder().setAck(Ack.getDefaultInstance())))
        }
    }

    @Test
    fun `many sequential connections leave nothing behind`() {
        val key = pairedKey()
        repeat(50) { Remote().use { r -> r.connect(key); r.send(r.seal(ping(1))); r.open() } }
        eventually { server.controlSessions().isEmpty() && server.pendingCount == 0 }
        eventually("threads to end") { Thread.getAllStackTraces().keys.none { it.name.startsWith("simbridge-TCP") } }
    }
}
