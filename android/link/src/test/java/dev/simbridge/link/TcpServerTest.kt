package dev.simbridge.link

import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.wifi.LocalPeerPolicy
import dev.simbridge.link.wifi.TcpServer
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.link.Preface
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.ContactsSyncRequest
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error
import dev.simbridge.protocol.v1.MarkThreadRead
import dev.simbridge.protocol.v1.Ping
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.SmsHistoryRequest
import dev.simbridge.protocol.v1.Unpair
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The module's Android-free parts together, over real TCP, with the Kotlin Initiator as the iPhone. */
class TcpServerTest {
    private val dir = tempDir()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val clock = LinkClock { System.nanoTime() / 1_000_000 }
    private val rKey = SoftwareKeyAgreement.generate()
    private val paired = PairedKeyFile(File(dir, "paired"))
    private val secrets = PairingSecrets(clock)
    private val store = FakeStore()
    private val sender = FakeSender()
    @Volatile private var battery = 50
    private val hub = LinkHub(
        executor, store, IncomingSms(store, MapWatermarks()), OutgoingSms(sender, File(dir, "outgoing")),
        object : SimSource { override fun current(): SimList = SimList.newBuilder().setDefaultSmsSubscriptionId(1).build() },
        object : DeviceStatusSource { override fun current(): DeviceStatus = DeviceStatus.newBuilder().setBatteryPercent(battery).build() },
        CallCenter(FakePhone({ _, _ -> }, {}), clock, { 0 }, { _, _ -> }),
    )
    private val server = LinkServer(rKey, paired, secrets, clock, hub, eventExecutor = executor)
    private val tcp = TcpServer(server, LocalPeerPolicy(allowLoopback = true))
    private val key = SoftwareKeyAgreement.generate()

    @After
    fun tearDown() {
        tcp.close()
        server.stop()
        executor.shutdownNow()
    }

    private fun Remote(port: Int = tcp.port) = Remote(port, key, rKey.publicKey)

    private fun pairedRemote(): Remote {
        paired.add(key.publicKey)
        return Remote().connect()
    }

    @Test
    fun `pairing over TCP, then state, a pushed SMS, its resend and confirmation`() {
        store.rows += sms(1)
        val offer = secrets.open()
        Remote().use { r ->
            r.connect(HandshakeMode.PAIR, offer.secret)
            assertTrue(r.receive().hasCallSnapshot())
            assertTrue(r.receive().hasSimList())
            assertEquals(50, r.receive().deviceStatus.batteryPercent)
            store.rows += sms(2)
            hub.onInboxChanged()
            assertEquals("old messages are history", 2L, r.receiveUntil { it.hasSmsReceived() }.smsReceived.message.id)
        } // closed without an Ack
        assertTrue(PairedKeyFile(File(dir, "paired")).isPaired(key.publicKey))
        Remote().use { r ->
            r.connect()
            val again = r.receiveUntil { it.hasSmsReceived() }
            assertEquals(2L, again.smsReceived.message.id)
            r.ack(again)
            r.reply(r.send { ping = Ping.getDefaultInstance() })
        }
        Remote().use { r ->
            r.connect()
            eventually { server.controlSessions().size == 1 }
            store.rows += sms(3)
            hub.onInboxChanged()
            assertEquals("2 was confirmed", 3L, r.receiveUntil { it.hasSmsReceived() }.smsReceived.message.id)
        }
    }

    @Test
    fun `send, status and history requests`() {
        pairedRemote().use { r ->
            assertTrue(r.reply(r.send { sendSms = sendSms(subscription = 2) }).hasAck())
            assertEquals(dev.simbridge.protocol.v1.SmsStatus.State.QUEUED, r.receiveUntil { it.hasSmsStatus() }.smsStatus.state)
            hub.onPartSent(sender.sent.single().token, 0, 0, 5)
            assertEquals(dev.simbridge.protocol.v1.SmsStatus.State.SENT, r.receiveUntil { it.hasSmsStatus() }.smsStatus.state)
            store.rows += listOf(sms(1), sms(2))
            val page = r.reply(r.send { smsHistoryRequest = SmsHistoryRequest.newBuilder().setLimit(1).build() }).smsHistoryPage
            assertEquals(2L, page.messagesList.single().id)
            assertTrue(page.hasMore)
            assertEquals(Error.Code.INVALID_ARGUMENT, r.reply(r.send { smsHistoryRequest = SmsHistoryRequest.newBuilder().setThreadId(-5).build() }).error.code)
            store.denied = true
            assertEquals(Error.Code.PERMISSION_DENIED, r.reply(r.send { smsHistoryRequest = SmsHistoryRequest.getDefaultInstance() }).error.code)
        }
    }

    @Test
    fun `everything not built yet is unsupported`() {
        pairedRemote().use { r ->
            for (build in listOf<Envelope.Builder.() -> Unit>(
                { markThreadRead = MarkThreadRead.getDefaultInstance() },
                { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() },
                { callState = CallState.getDefaultInstance() },
            )) assertEquals(Error.Code.UNSUPPORTED, r.reply(r.send(build)).error.code)
        }
    }

    @Test
    fun `device status is sent only when it changed`() {
        pairedRemote().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            hub.onDeviceChanged()
            battery = 49
            hub.onDeviceChanged()
            // The first notice may still be unknown to the hub's comparison; the last state must arrive.
            assertEquals(49, r.receiveUntil { it.deviceStatus.batteryPercent == 49 }.deviceStatus.batteryPercent)
            hub.onDeviceChanged()
            hub.onDeviceChanged()
            val pong = r.send { ping = Ping.getDefaultInstance() }
            val next = r.receive()
            assertEquals("nothing but the Pong", pong, next.inReplyTo)
        }
    }

    @Test
    fun `the SMS broadcast finds a message stored a little later and then finishes`() {
        pairedRemote().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            eventually { server.controlSessions().size == 1 }
            r.reply(r.send { smsHistoryRequest = SmsHistoryRequest.getDefaultInstance() }) // the hub has set the mark
            val done = CountDownLatch(1)
            hub.onSmsBroadcast { done.countDown() }
            Thread.sleep(100)
            synchronized(store) { store.rows += sms(9) }
            assertEquals(9L, r.receiveUntil { it.hasSmsReceived() }.smsReceived.message.id)
            assertFalse("finishes only after the last look", done.await(10, TimeUnit.MILLISECONDS))
            assertTrue(done.await(20, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `the SMS broadcast finishes even when the hub is gone`() {
        executor.shutdownNow()
        val done = CountDownLatch(1)
        hub.onSmsBroadcast { done.countDown() }
        assertTrue(done.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun `unpairing ends the connection and forgets the phone`() {
        pairedRemote().use { r ->
            eventually { server.controlSessions().size == 1 }
            server.unpair(key.publicKey)
            hub.onUnpaired(key.publicKey)
            r.receiveUntil { it.hasUnpair() }
            assertTrue(server.controlSessions().isEmpty())
        }
        assertFalse(paired.isPaired(key.publicKey))
        Remote().use { r ->
            r.socket.getOutputStream().write(byteArrayOf(Preface.CONTROL))
            Framing.write(r.socket.getOutputStream(), Initiator(key, rKey.publicKey, HandshakeMode.RESUME).clientHello())
            assertNull(r.receiveRaw())
        }
    }

    @Test
    fun `an Unpair from the iPhone forgets it`() {
        pairedRemote().use { r ->
            eventually { server.controlSessions().size == 1 }
            r.send { sendSms = sendSms() }
            r.receiveUntil { it.hasSmsStatus() }
            r.send { unpair = Unpair.getDefaultInstance() }
            while (r.receiveRaw() != null) Unit
        }
        assertFalse(paired.isPaired(key.publicKey) || PairedKeyFile(File(dir, "paired")).isPaired(key.publicKey))
        eventually { File(dir, "outgoing").readLines().size == 2 }
        Remote().use { r ->
            r.socket.getOutputStream().write(byteArrayOf(Preface.CONTROL))
            Framing.write(r.socket.getOutputStream(), Initiator(key, rKey.publicKey, HandshakeMode.RESUME).clientHello())
            assertNull(r.receiveRaw())
        }
    }

    @Test
    fun `accepted sockets are configured, refused ones are not`() {
        val configured = CopyOnWriteArrayList<Socket>()
        TcpServer(server, LocalPeerPolicy(allowLoopback = true), configured::add).use { own ->
            Remote(own.port).use { eventually { configured.size == 1 } }
        }
        TcpServer(server, LocalPeerPolicy(), configured::add).use { strict -> Remote(strict.port).use { assertNull(it.receiveRaw()) } }
        assertEquals(1, configured.size)
    }

    @Test
    fun `a peer that the policy refuses is closed before it costs anything`() {
        TcpServer(server, LocalPeerPolicy()).use { strict ->
            List(5) { Remote(strict.port) }.forEach {
                assertNull(it.receiveRaw())
                it.close()
            }
            assertEquals(0, server.pendingCount)
        }
    }

    @Test
    fun `at most three unauthenticated sockets, and closing the server frees the port`() {
        val open = List(3) { Remote() }
        eventually { server.pendingCount == 3 }
        Remote().use { assertNull(it.receiveRaw()) }
        open.forEach { it.close() }
        eventually { server.pendingCount == 0 }
        val port = tcp.port
        tcp.close()
        val refused = try {
            Socket(InetAddress.getByName("127.0.0.1"), port).use { it.soTimeout = 5_000; it.getInputStream().read() < 0 }
        } catch (_: IOException) {
            true
        }
        assertTrue(refused)
    }
}
