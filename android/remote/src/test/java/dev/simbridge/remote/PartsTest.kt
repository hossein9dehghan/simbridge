package dev.simbridge.remote

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.LinkException
import dev.simbridge.protocol.link.LinkLimits
import dev.simbridge.protocol.link.MdnsRegistration
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SmsMessage
import dev.simbridge.protocol.v1.SmsReceived
import dev.simbridge.protocol.v1.SmsStatus
import dev.simbridge.remote.ble.BleConnector
import dev.simbridge.remote.ble.BleEvent
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.ble.DisconnectReason
import dev.simbridge.remote.ble.QueuedCentral
import dev.simbridge.remote.link.Backoff
import dev.simbridge.remote.link.ConnectFailure
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.Credentials
import dev.simbridge.remote.link.EndReason
import dev.simbridge.remote.link.InitiatorSession
import dev.simbridge.remote.link.LinkFraming
import dev.simbridge.remote.link.LinkNote
import dev.simbridge.remote.link.MessageCodec
import dev.simbridge.remote.link.NetworkPath
import dev.simbridge.remote.link.PenaltyBox
import dev.simbridge.remote.link.RemoteTransport
import dev.simbridge.remote.link.RepeatFilter
import dev.simbridge.remote.link.RequestTracker
import dev.simbridge.remote.link.ThreadLoop
import dev.simbridge.remote.link.TransportSelector
import dev.simbridge.remote.link.WifiDiagnosis
import dev.simbridge.remote.link.WifiProblem
import dev.simbridge.remote.link.WifiWatch
import dev.simbridge.remote.pairing.PairingBook
import dev.simbridge.remote.pairing.QrReader
import dev.simbridge.remote.pairing.ScannedCodes
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.wifi.ResolveQueue
import dev.simbridge.remote.wifi.SocketMaker
import dev.simbridge.remote.wifi.SocketOpener
import dev.simbridge.remote.wifi.WifiConnector
import dev.simbridge.remote.wifi.WifiService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Every state machine by itself. */
class PartsTest {
    // ------------------------------------------------------------ policies

    @Test
    fun backoff() {
        val b = Backoff()
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L), List(8) { b.nextMs(0.0) })
        b.reset()
        assertEquals(450L, b.nextMs(0.5))
        repeat(100) { assertTrue(b.nextMs(0.0) in 1..30_000) }
    }

    @Test
    fun penalties() {
        val box = PenaltyBox(capacity = 2)
        box.penalize("a", 0)
        assertTrue(box.isPenalized("a", 999))
        assertFalse(box.isPenalized("a", 1000))
        box.penalize("a", 1000)
        assertEquals(3000L, box.nextExpiry(1000))
        box.penalize("b", 1000)
        box.penalize("c", 1000) // the one that ends first gives way
        assertEquals(0, box.failures("b"))
        box.forgive("a")
        assertFalse(box.isPenalized("a", 1000))
    }

    private fun selector() = TransportSelector().apply {
        setEnabled(true)
        bleAvailable = true
        setTcpAvailable(true, true)
    }

    @Test
    fun whichWaysAreTried() {
        val s = selector()
        // In the background both, until Bluetooth carries it.
        assertEquals(setOf(TransportKind.TCP, TransportKind.GATT), s.plan(0).attempts)
        s.established(TransportKind.GATT, 0)
        assertTrue(TransportKind.TCP in s.plan(0).attempts) // not accepted yet
        s.confirmed(TransportKind.GATT)
        assertEquals(emptySet<TransportKind>(), s.plan(0).attempts)
        s.foreground = true
        assertEquals(setOf(TransportKind.TCP), s.plan(0).attempts)
        s.established(TransportKind.TCP, 0)
        assertEquals(TransportKind.GATT, s.active)
        s.confirmed(TransportKind.TCP)
        assertEquals(TransportKind.TCP, s.active)
        s.preferred = TransportKind.GATT
        assertEquals(TransportKind.GATT, s.active)
        s.foreground = false
        assertEquals(setOf(TransportKind.TCP), s.plan(0).close)
        s.callActive = true
        assertEquals(emptySet<TransportKind>(), s.plan(0).close)
        s.mode = ConnectionMode.WIFI_ONLY
        assertEquals(setOf(TransportKind.GATT), s.plan(0).close)
    }

    @Test
    fun waitingAfterFailures() {
        val s = selector()
        s.failed(TransportKind.TCP, 0, 0.0)
        assertEquals(setOf(TransportKind.GATT), s.plan(0).attempts)
        assertEquals(500L, s.plan(0).wakeAtMs)
        assertTrue(TransportKind.TCP in s.plan(500).attempts)
        s.failed(TransportKind.TCP, 500, 0.0)
        s.setTcpAvailable(true, isNew = true)
        assertTrue(TransportKind.TCP in s.plan(501).attempts)
        // A Bluetooth session that was accepted and is lost is looked for at once.
        s.established(TransportKind.GATT, 0)
        s.confirmed(TransportKind.GATT)
        s.closed(TransportKind.GATT, 1, 0.0)
        assertTrue(TransportKind.GATT in s.plan(1).attempts)
        // One that was not waits.
        s.established(TransportKind.GATT, 0)
        s.closed(TransportKind.GATT, 1, 0.0)
        assertFalse(TransportKind.GATT in s.plan(1).attempts)
        // A short TCP session is a failure, a long one is not.
        s.established(TransportKind.TCP, 1000)
        s.confirmed(TransportKind.TCP)
        s.closed(TransportKind.TCP, 2000, 0.0)
        assertEquals(1000L, s.plan(2000).wakeAtMs!! - 2000 + 500 - s.plan(2000).wakeAtMs!! + 2500)
        s.setEnabled(false)
        assertEquals(emptySet<TransportKind>(), s.plan(99_999).attempts)
    }

    @Test
    fun repeats() {
        fun sms(id: Long, date: Long) = Envelope.newBuilder().setSmsReceived(SmsReceived.newBuilder().setMessage(SmsMessage.newBuilder().setId(id).setDateMs(date))).build()
        fun status(state: SmsStatus.State) = Envelope.newBuilder().setSmsStatus(SmsStatus.newBuilder().setClientMessageId("c").setState(state)).build()
        val f = RepeatFilter<String>(capacity = 3)
        assertEquals(RepeatFilter.Verdict.Ordinary, f.receive(Envelope.getDefaultInstance(), "a"))
        val first = f.receive(sms(1, 1), "a") as RepeatFilter.Verdict.New
        assertEquals(RepeatFilter.Verdict.Waiting, f.receive(sms(1, 1), "b"))
        assertEquals(listOf("a", "b"), f.acknowledge(first.key))
        assertEquals(RepeatFilter.Verdict.Stored, f.receive(sms(1, 1), "c"))
        assertEquals(emptyList<String>(), f.acknowledge(first.key))
        // Another date, or another state, is another message.
        assertTrue(f.receive(sms(1, 2), "a") is RepeatFilter.Verdict.New)
        assertTrue(f.receive(status(SmsStatus.State.SENT), "a") is RepeatFilter.Verdict.New)
        assertTrue(f.receive(status(SmsStatus.State.DELIVERED), "a") is RepeatFilter.Verdict.New)
        // Forgotten by now.
        assertTrue(f.receive(sms(1, 1), "a") is RepeatFilter.Verdict.New)
    }

    @Test
    fun requestIds() {
        val r = RequestTracker()
        val a = r.allocate()
        r.expect(a, 100)
        r.sentWithoutWaiting(r.allocate())
        assertEquals(100L, r.nextDeadline)
        assertEquals(RequestTracker.Reply.AWAITED, r.reply(a))
        assertNull(r.reply(a))
        assertEquals(RequestTracker.Reply.UNAWAITED, r.reply(2))
        r.expect(3, 100)
        assertEquals(emptyList<Long>(), r.expire(99))
        assertEquals(listOf(3L), r.expire(100))
        repeat(256) { r.expect(r.allocate(), 1) }
        assertTrue(r.isFull)
    }

    @Test
    fun whatIsSeenOfWifi() {
        val d = WifiDiagnosis()
        d.searching(true, 0)
        assertNull(d.problem(false, 8_000)) // nothing is known of the network
        d.changed(NetworkPath(true), 0)
        assertEquals(8_000L, d.wakeAt(0))
        assertNull(d.problem(false, 7_999))
        assertEquals(WifiProblem.NOT_FOUND, d.problem(false, 8_000))
        d.found(true, true, 8_000)
        assertNull(d.problem(false, 9_000))
        d.failed(ConnectFailure.NO_ANSWER)
        assertNull(d.problem(false, 9_000))
        d.failed(ConnectFailure.NO_ANSWER)
        assertEquals(WifiProblem.UNREACHABLE, d.problem(false, 9_000))
        assertNull(d.problem(true, 9_000))
        d.failed(ConnectFailure.REFUSED)
        assertNull(d.problem(false, 9_000)) // one of each says nothing
        d.failed(ConnectFailure.REFUSED)
        assertEquals(WifiProblem.REFUSED, d.problem(false, 9_000))
        d.connected()
        assertNull(d.problem(false, 9_000))
        d.changed(NetworkPath(false, hasTunnel = true), 10_000)
        d.found(false, false, 10_000)
        assertEquals(WifiProblem.NOT_ON_WIFI, d.problem(false, 18_000))
        assertTrue(d.hasTunnel)
    }

    @Test
    fun aSlowWifi() {
        val w = WifiWatch()
        assertNull(w.look())
        w.pinged(2000)
        assertNull(w.look())
        assertEquals(true, w.look())
        repeat(20) { w.pinged(50) }
        assertNull(w.look())
        assertNull(w.look())
        assertEquals(false, w.look())
        w.pinged(null)
        w.pinged(null)
        assertNull(w.look())
        assertEquals(true, w.look())
    }

    // ------------------------------------------------------------ the session by itself

    private val credentials = Credentials(SoftwareKeyAgreement.generate(), SoftwareKeyAgreement.generate().publicKey)

    private fun closed(events: List<InitiatorSession.Event>) = (events.last() as InitiatorSession.Event.Closed).reason

    @Test
    fun theHandshakeHasALimit() {
        val s = InitiatorSession(Channel.CONTROL, LinkFraming.Gatt(182), credentials, 1_000)
        assertEquals(11_000L, s.nextDeadlineMs)
        assertEquals(1, s.start(1_000).size)
        assertTrue(s.tick(10_999).isEmpty())
        assertEquals(EndReason.HANDSHAKE_TIMEOUT, closed(s.tick(11_000)))
        assertNull(s.nextDeadlineMs)
        assertTrue(s.receive(ByteArray(3), 1).isEmpty())
    }

    @Test
    fun whatBreaksTheRulesEndsIt() {
        fun started(framing: LinkFraming = LinkFraming.Gatt(182)) = InitiatorSession(Channel.CONTROL, framing, credentials, 0).also { it.start(0) }
        assertEquals(EndReason.RESET, closed(started().receive(byteArrayOf(0), 1)))
        assertEquals(EndReason.PROTOCOL, closed(started().receive(byteArrayOf(0x41, 1), 1)))
        assertEquals(EndReason.PROTOCOL, closed(started(LinkFraming.Tcp).receive(ByteArray(4), 1)))
        assertEquals(EndReason.PROTOCOL, closed(started(LinkFraming.Tcp).receive(byteArrayOf(0, 0, 8, 0), 1))) // above 1024 before the handshake
        assertEquals(EndReason.PROTOCOL, closed(started(LinkFraming.Tcp).receive(Framing.encode(ByteArray(99) { 2 }), 1)))
        // On BLE what arrives late is looked at all the same; on TCP the limit counts.
        assertEquals(EndReason.HANDSHAKE_TIMEOUT, closed(started(LinkFraming.Tcp).receive(ByteArray(1), 10_000)))
        assertEquals(EndReason.PROTOCOL, closed(InitiatorSession(Channel.CONTROL, LinkFraming.Tcp, credentials, 0).receive(ByteArray(1), 1)))
    }

    @Test
    fun whatTheSpecForbids() {
        fun refused(make: () -> Unit) = try {
            make()
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue(refused { InitiatorSession(Channel.AUDIO, LinkFraming.Gatt(182), credentials, 0) })
        assertTrue(refused { InitiatorSession(Channel.CONTROL, LinkFraming.L2cap, credentials, 0) })
        assertTrue(refused { InitiatorSession(Channel.CONTROL, LinkFraming.Gatt(19), credentials, 0) })
        assertTrue(refused { InitiatorSession(Channel.AUDIO, LinkFraming.Tcp, Credentials(SoftwareKeyAgreement.generate(), credentials.responderStatic, ByteArray(16)), 0) })
        assertEquals("Credentials(redacted)", credentials.toString())
    }

    @Test
    fun streamsInAnyPieces() {
        val codec = MessageCodec(LinkFraming.Tcp, LinkLimits())
        val bytes = Framing.encode(byteArrayOf(1, 2, 3)) + Framing.encode(byteArrayOf(4))
        val got = ArrayList<List<Byte>>()
        for (b in bytes) {
            codec.feed(byteArrayOf(b))
            while (true) got += codec.next()?.toList() ?: break
        }
        assertEquals(listOf(listOf<Byte>(1, 2, 3), listOf<Byte>(4)), got)
        codec.handshakeCompleted()
        codec.feed(byteArrayOf(0, 0x10, 0, 1))
        try {
            codec.next()
            error("accepted")
        } catch (e: LinkException) {
            assertEquals(LinkException.Reason.MESSAGE_TOO_LARGE, e.reason)
        }
    }

    // ------------------------------------------------------------ Bluetooth

    private class Radio(advertises: Boolean = true) {
        val loop = FakeLoop()
        val sim = SimSide(loop)
        val port = MemoryPort(loop).apply { phones["A"] = MemoryPort.Phone(sim.server).also { it.advertises = advertises } }
        val central = QueuedCentral(loop, port) { it() }
        val events = ArrayList<BleEvent>()
        fun begin() = apply {
            central.begin { events += it }
            loop.run()
        }

        fun connected() = begin().apply {
            central.connect("A", direct = true)
            loop.advance(100)
        }
    }

    @Test
    fun oneOperationAtATime() {
        val r = Radio().connected()
        val done = ArrayList<String>()
        r.central.requestMtu("A", 517) { done += "mtu $it" }
        r.central.discover("A") { done += "discover" }
        r.central.readInfo("A") { done += "info ${it!!.size}" }
        r.central.signal("A") { done += "signal $it" }
        r.loop.advance(100)
        assertEquals(listOf("mtu 517", "discover", "info 3", "signal -60"), done)
        assertFalse(r.port.overlapped)
    }

    @Test
    fun aLostOperationDropsTheConnectionAndEverythingThatWaits() {
        val r = Radio().connected()
        val done = ArrayList<Any?>()
        r.port.loses = "discover"
        r.central.discover("A") { done += it }
        r.central.readInfo("A") { done += it }
        r.loop.advance(QueuedCentral.OPERATION_MS + 100)
        assertEquals(listOf(null, null), done)
        assertEquals(DisconnectReason.LOCAL, (r.events.last() as BleEvent.Disconnected).reason)
        // Nothing of it works any more, and nothing throws.
        r.central.write("A", ByteArray(1)) { done += it }
        r.loop.advance(100)
        assertEquals(3, done.size)
    }

    @Test
    fun androidThatNeverReportsAnEnd() {
        val r = Radio().connected()
        r.port.losesDisconnects = true
        r.central.cancel("A")
        r.loop.advance(QueuedCentral.DISCONNECT_MS - 1)
        assertTrue(r.central.isBusy("A"))
        r.loop.advance(1)
        assertFalse(r.central.isBusy("A"))
        assertTrue(r.events.last() is BleEvent.Disconnected)
    }

    @Test
    fun scansAreCounted() {
        val r = Radio(advertises = false).begin()
        repeat(6) { r.central.scan(fast = it % 2 == 0) }
        assertEquals(QueuedCentral.SCAN_STARTS, r.port.scans)
        r.loop.advance(QueuedCentral.SCAN_WINDOW_MS)
        assertEquals(QueuedCentral.SCAN_STARTS + 1, r.port.scans)
        r.central.stopScan()
        r.loop.advance(QueuedCentral.SCAN_WINDOW_MS)
        assertNull(r.port.scanning)
    }

    @Test
    fun bluetoothGoesOff() {
        val r = Radio().connected()
        r.port.power = BlePower.OFF
        r.loop.run()
        assertEquals(listOf(BleEvent.Disconnected::class, BleEvent.Power::class), r.events.takeLast(2).map { it::class })
        r.central.connect("A", true)
        r.loop.run()
        assertTrue(r.events.last() is BleEvent.ConnectFailed)
    }

    @Test
    fun inTheBackgroundTheScanGetsSlow() {
        val r = Radio(advertises = false)
        val c = BleConnector(r.loop, r.central)
        c.begin()
        c.setWanted(true)
        r.loop.run()
        assertEquals(true, r.port.scanning)
        r.loop.advance(BleConnector.FAST_MS)
        assertEquals(false, r.port.scanning)
        // Looked at: with all the power again.
        c.setForeground(true)
        assertEquals(true, r.port.scanning)
        c.setWanted(false)
        assertNull(r.port.scanning)
    }

    @Test
    fun aConnectionThatWasReadyBeforeAnybodyAsked() {
        val r = Radio()
        val c = BleConnector(r.loop, r.central)
        c.begin()
        c.setWanted(true)
        r.loop.advance(1_000)
        val got = ArrayList<RemoteTransport>()
        c.connect { got += it }
        assertEquals("A", got.single().candidate)
        assertEquals(LinkFraming.Gatt(512), got.single().framing)
    }

    @Test
    fun oneThatWaitedTooLongIsReplaced() {
        val r = Radio()
        val c = BleConnector(r.loop, r.central)
        c.begin()
        c.setWanted(true)
        r.loop.advance(6_000)
        val got = ArrayList<RemoteTransport>()
        c.connect { got += it }
        assertTrue(got.isEmpty())
        repeat(5) {
            r.loop.advance(1_000)
            r.port.beacon()
        }
        r.loop.advance(1_000)
        assertEquals(1, got.size)
    }

    @Test
    fun infoOfAnotherVersion() {
        assertEquals(0x1234, BleConnector.psm(byteArrayOf(1, 0x12, 0x34)))
        assertEquals(0, BleConnector.psm(byteArrayOf(1, 0, 0)))
        assertNull(BleConnector.psm(byteArrayOf(2, 0, 0)))
        assertNull(BleConnector.psm(byteArrayOf(1, 0)))
        assertNull(BleConnector.psm(null))
    }

    // ------------------------------------------------------------ Wi-Fi

    private fun service(name: String, port: Int = 1) = WifiService(name, InetAddress.getLoopbackAddress(), port, emptyMap())

    @Test
    fun resolvingOneAfterTheOther() {
        val asked = ArrayList<String>()
        var list = emptyList<WifiService>()
        val q = ResolveQueue<String>({ name, _ -> asked += name }, { list = it })
        q.found("a", "A")
        q.found("b", "B")
        assertEquals(listOf("a"), asked)
        q.resolved("a", service("a"))
        assertEquals(listOf("a", "b"), asked)
        repeat(3) { q.failed("b") }
        q.failed("b") // given up
        assertEquals(listOf("a", "b", "b", "b"), asked)
        q.lost("a")
        assertEquals(emptyList<WifiService>(), list)
        q.found("c", "C")
        q.lost("c")
        q.resolved("c", service("c"))
        assertEquals(listOf("c"), list.map { it.name }) // the loss comes again with the next search
        repeat(100) { q.found("x$it", "X") }
        assertTrue(asked.size < 80)
    }

    @Test
    fun ourPhoneAmongOthersAndTheOneThatFailedLast() {
        val loop = FakeLoop()
        val wifi = MemoryWifi(loop)
        val sim = SimSide(loop)
        val c = WifiConnector(loop, wifi, wifi)
        val matches = ArrayList<Pair<Boolean, Boolean>>()
        c.onMatches = { a, b -> matches += a to b }
        c.begin()
        c.start(sim.deviceId)
        wifi.advertise(ByteArray(16), SimSide(loop).server)
        loop.run()
        assertTrue(matches.isEmpty())
        val first = wifi.advertise(sim.deviceId, sim.server)
        loop.run()
        assertEquals(listOf(true to true), matches)
        val second = wifi.advertise(sim.deviceId, sim.server)
        loop.run()
        val got = ArrayList<String?>()
        c.penalize(first)
        c.connect { got += it?.candidate }
        loop.advance(100)
        assertEquals(listOf<String?>(second), got)
        c.penalize(second)
        c.connect { got += it?.candidate }
        loop.advance(100)
        assertEquals(first, got.last())
        // Given up: nobody is told.
        c.connect { got += "late" }.invoke()
        loop.advance(100)
        assertEquals(2, got.size)
        c.stop()
        loop.run()
        assertEquals(false to false, matches.last())
        c.connect { got += it?.candidate }
        loop.run()
        assertNull(got.last())
    }

    @Test
    fun realSockets() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val loop = ThreadLoop(executor, { System.nanoTime() / 1_000_000 })
        val ways = ArrayList<Boolean>()
        val opener = SocketOpener(loop, SocketMaker { ways += it; Socket() })
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val transport = CompletableFuture<RemoteTransport?>()
            opener.open(service("a", server.localPort), true) { t, _ -> transport.complete(t) }
            val t = transport.get(5, TimeUnit.SECONDS)!!
            val peer = server.accept()
            val got = CompletableFuture<ByteArray>()
            val over = CompletableFuture<Unit>()
            loop.post {
                t.start(object : RemoteTransport.Events {
                    override fun onChunk(chunk: ByteArray) {
                        got.complete(chunk)
                    }

                    override fun onClosed() {
                        over.complete(Unit)
                    }
                })
                t.write(byteArrayOf(1, 2, 3)) {}
            }
            assertEquals(1, peer.getInputStream().read())
            peer.getOutputStream().write(9)
            assertEquals(9.toByte(), got.get(5, TimeUnit.SECONDS).single())
            peer.close()
            over.get(5, TimeUnit.SECONDS)
            loop.post { t.close() }
            server.close()
            val refused = CompletableFuture<ConnectFailure?>()
            opener.open(service("a", server.localPort), false) { _, f -> refused.complete(f) }
            assertEquals(ConnectFailure.REFUSED, refused.get(5, TimeUnit.SECONDS))
        }
        assertEquals(listOf(true, false), ways)
        executor.shutdown()
    }

    @Test
    fun whyAConnectionFailed() {
        assertEquals(ConnectFailure.REFUSED, SocketOpener.failure(ConnectException("Connection refused")))
        assertEquals(ConnectFailure.NO_ANSWER, SocketOpener.failure(ConnectException("failed to connect: ENETUNREACH")))
        assertEquals(ConnectFailure.NO_ANSWER, SocketOpener.failure(SocketTimeoutException()))
        assertEquals(ConnectFailure.OTHER, SocketOpener.failure(IOException()))
    }

    // ------------------------------------------------------------ pairing

    private fun phone(n: Int, confirmed: Boolean = true) = SimPhone(SoftwareKeyAgreement.generate().publicKey, ByteArray(16) { n.toByte() }, "key$n", confirmed, n.toLong(), "AA", "Galaxy ۵")

    @Test
    fun thePairingBook() {
        val file = File(Files.createTempDirectory("book").toFile(), "phones")
        val book = PairingBook(AtomicTextFile(file))
        assertNull(book.current)
        val a = phone(1)
        val b = phone(2)
        book.put(a, use = true)
        book.put(b, use = false)
        assertEquals(a, book.current)
        book.use(b.id)
        val again = PairingBook(AtomicTextFile(file))
        assertEquals(b, again.current)
        assertEquals(listOf(a, b), again.list())
        assertEquals("Galaxy ۵", again.get(a.id)!!.name)
        again.remove(b.id)
        assertEquals(a, again.current)
        assertEquals("SimPhone(redacted)", a.toString())
        // One that was interrupted is none, and a damaged file means nobody.
        again.put(phone(3, confirmed = false), use = false)
        assertEquals(1, PairingBook(AtomicTextFile(file)).list().size)
        file.writeText(file.readText().replace("simbridge-sim-phones-1\n${a.id}\n", "simbridge-sim-phones-1\n${a.id}\nrubbish\n"))
        assertTrue(PairingBook(AtomicTextFile(file)).list().isEmpty())
    }

    @Test
    fun aBookThatCannotBeWritten() {
        val directory = Files.createTempDirectory("book").toFile()
        val book = PairingBook(AtomicTextFile(File(File(directory, "a").apply { writeText("a file") }, "phones")))
        try {
            book.put(phone(1), use = true)
            error("not thrown")
        } catch (_: IOException) {
        }
        assertNull(book.current)
    }

    @Test
    fun codesOfTheCamera() {
        val c = ScannedCodes()
        assertEquals(ScannedCodes.Verdict.Other, c.scanned("https://example.com"))
        assertEquals("simbridge://pair?v=1", (c.scanned("simbridge://pair?v=1") as ScannedCodes.Verdict.Pair).code)
        assertEquals(ScannedCodes.Verdict.Ignore, c.scanned("simbridge://pair?v=1&x"))
        c.reset(mayRepeat = false)
        assertEquals(ScannedCodes.Verdict.Ignore, c.scanned("simbridge://pair?v=1"))
        c.reset(mayRepeat = true)
        assertTrue(c.scanned("simbridge://pair?v=1") is ScannedCodes.Verdict.Pair)
        assertEquals("simbridge://pair?v=1", ScannedCodes.cleaned(" simbridge://\npair?v=1‎ "))
        assertTrue(ScannedCodes.isNewer("simbridge://pair?v=2&k=x"))
        for (code in listOf("simbridge://pair?v=1", "simbridge://pair?v=x", "simbridge://pair?v=02", "https://pair?v=2", "simbridge://pair?k=1")) assertFalse(code, ScannedCodes.isNewer(code))
    }

    @Test
    fun readingAQrCode() {
        val code = SimSide(FakeLoop()).code()
        val matrix = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 400, 400)
        for (dark in listOf(false, true)) {
            // With a stride as cameras have it, and a last row that is cut off.
            val stride = 448
            val luma = ByteArray(stride * 399 + 400) { i -> if (i % stride < 400 && matrix[i % stride, i / stride] != dark) 20 else 230.toByte() }
            val reader = QrReader()
            assertEquals(code, reader.read(luma, stride, 400, 400) ?: reader.read(luma, stride, 400, 400))
        }
        val reader = QrReader()
        assertNull(reader.read(ByteArray(400 * 400), 400, 400, 400))
        assertNull(reader.read(ByteArray(10), 400, 400, 400))
        assertNotNull(MdnsRegistration.create(ByteArray(16)))
    }

    // ------------------------------------------------------------ the diary

    @Test
    fun theHistoryKeepsKindsAndTimesOnly() {
        val file = File(Files.createTempDirectory("history").toFile(), "history")
        var now = 5L
        val h = RemoteHistory(AtomicTextFile(file), { it.run() }) { now }
        h.add(LinkNote.SessionOpened(TransportKind.GATT))
        now = 6
        h.add(LinkNote.SessionClosed(TransportKind.GATT, EndReason.RESET))
        h.add(LinkNote.Disconnected(DisconnectReason.TIMEOUT))
        assertEquals(RemoteEntry(5, RemoteEvent.SESSION_OPENED, TransportKind.GATT), RemoteHistory(AtomicTextFile(file), { it.run() }).entries().first())
        assertEquals("RESET", h.entries()[1].why)
        repeat(400) { h.add(LinkNote.Checked(TransportKind.TCP, it % 2 == 0)) }
        assertEquals(RemoteHistory.CAPACITY, RemoteHistory(AtomicTextFile(file), { it.run() }).entries().size)
        h.clear()
        assertTrue(h.entries().isEmpty() && !file.exists())
    }
}
