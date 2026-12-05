package dev.simbridge.link.second

import dev.simbridge.link.EventSplit
import dev.simbridge.link.LinkHub
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.PhoneSync
import dev.simbridge.link.audio.AudioBridge
import dev.simbridge.link.block.BlockBook
import dev.simbridge.link.block.BlockDesk
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.call.RejectText
import dev.simbridge.link.call.TakenCall
import dev.simbridge.link.several.ElsewhereDesk
import dev.simbridge.link.calllog.CallLogSync
import dev.simbridge.link.checkup.CheckupDesk
import dev.simbridge.link.controls.ControlDesk
import dev.simbridge.link.files.FileCenter
import dev.simbridge.link.files.FileDesk
import dev.simbridge.link.files.IncomingFiles
import dev.simbridge.link.files.OutgoingFiles
import dev.simbridge.link.harness.FakeNotifications
import dev.simbridge.link.harness.FakeRinger
import dev.simbridge.link.harness.FakeSink
import dev.simbridge.link.harness.FakeUssd
import dev.simbridge.link.mirror.MirrorDesk
import dev.simbridge.link.ring.RingDesk
import dev.simbridge.link.ussd.UssdDesk
import dev.simbridge.link.contacts.ContactSaver
import dev.simbridge.link.contacts.ContactSync
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.harness.Air
import dev.simbridge.link.harness.FakeAlarm
import dev.simbridge.link.harness.FakeBook
import dev.simbridge.link.harness.FakeCallLog
import dev.simbridge.link.harness.FakeCheckup
import dev.simbridge.link.harness.FakeContacts
import dev.simbridge.link.harness.FakeMms
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.harness.FakeSound
import dev.simbridge.link.harness.RadioBridge
import dev.simbridge.link.mms.MmsSync
import dev.simbridge.link.rows.Bound
import dev.simbridge.link.rows.Row
import dev.simbridge.link.rows.RowDesk
import dev.simbridge.link.rows.RowStore
import dev.simbridge.link.rows.RowsPort
import dev.simbridge.link.scheduled.ScheduledDesk
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.sms.SmsSender
import dev.simbridge.link.sms.SmsStore
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.tempDir
import dev.simbridge.link.wifi.LocalPeerPolicy
import dev.simbridge.link.wifi.TcpServer
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTimer
import dev.simbridge.protocol.link.MdnsRegistration
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.BlockState
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.protocol.v1.RowKind
import dev.simbridge.protocol.v1.Sim
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.SmsMessage
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.remote.FakeCallSystem
import dev.simbridge.remote.JdbcSql
import dev.simbridge.remote.MemoryKeys
import dev.simbridge.remote.RemoteLink
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.ToneHardware
import dev.simbridge.remote.audio.CallAudio
import dev.simbridge.remote.audio.PumpDevice
import dev.simbridge.remote.audio.SoundCarrier
import dev.simbridge.remote.ble.BleConnector
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.ble.ByteStream
import dev.simbridge.remote.ble.CentralPort
import dev.simbridge.remote.ble.DisconnectReason
import dev.simbridge.remote.ble.QueuedCentral
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.RemoteCalls
import dev.simbridge.remote.call.SoundOutputs
import dev.simbridge.remote.link.LinkClient
import dev.simbridge.remote.link.NetworkPath
import dev.simbridge.remote.link.ThreadLoop
import dev.simbridge.remote.pairing.PairingBook
import dev.simbridge.remote.store.AesSeal
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.sync.ContactOutbox
import dev.simbridge.remote.sync.FileShelf
import dev.simbridge.remote.sync.FileTransfers
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.MessageSync
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.wifi.SocketMaker
import dev.simbridge.remote.wifi.SocketOpener
import dev.simbridge.remote.wifi.WifiBrowser
import dev.simbridge.remote.wifi.WifiConnector
import dev.simbridge.remote.wifi.WifiService
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

/** Android's SMS as both the queues and the desk for reading and deleting see them. Thread-safe. */
internal class Inbox : SmsStore, RowStore {
    private val rows = TreeMap<Long, SmsMessage>()
    private var next = 1L

    @Synchronized
    fun add(address: String, body: String, box: SmsMessage.Box = SmsMessage.Box.INBOX, date: Long = System.currentTimeMillis(), read: Boolean = box != SmsMessage.Box.INBOX, thread: Long = if (address.endsWith("0")) 1 else 2): Long {
        val id = next++
        rows[id] = SmsMessage.newBuilder().setId(id).setThreadId(thread).setAddress(address).setBody(body).setDateMs(date).setBox(box).setSubscriptionId(1).setRead(read).build()
        return id
    }

    @Synchronized
    fun all(): List<SmsMessage> = rows.values.toList()

    @Synchronized
    fun remove(id: Long) = rows.remove(id)

    @Synchronized
    fun read(id: Long) {
        rows[id]?.let { rows[id] = it.toBuilder().setRead(true).build() }
    }

    @Synchronized
    override fun maxInboxId() = rows.values.filter { it.box == SmsMessage.Box.INBOX }.maxOfOrNull { it.id } ?: 0

    @Synchronized
    override fun inboxAfter(id: Long, limit: Int) = rows.values.filter { it.box == SmsMessage.Box.INBOX && it.id > id }.take(limit)

    @Synchronized
    override fun history(threadId: Long, beforeDateMs: Long, limit: Int) = rows.values.filter { (threadId == 0L || it.threadId == threadId) && (beforeDateMs == 0L || it.dateMs < beforeDateMs) }
        .sortedWith(compareByDescending<SmsMessage> { it.dateMs }.thenByDescending { it.id }).take(limit)

    @Synchronized
    override fun historyAt(threadId: Long, dateMs: Long, limit: Int) = rows.values.filter { (threadId == 0L || it.threadId == threadId) && it.dateMs == dateMs }.sortedByDescending { it.id }.take(limit)

    @Synchronized
    override fun byId(id: Long): SmsMessage? = rows[id]

    override val hasAddress = true
    override val mayBeEmpty = false
    override val dropsFrom = Int.MAX_VALUE
    private fun row(m: SmsMessage) = Row(m.id, m.dateMs, m.box == SmsMessage.Box.INBOX, m.read, m.threadId, m.address)

    @Synchronized
    override fun each(row: (Row) -> Unit) = rows.values.forEach { row(row(it)) }

    @Synchronized
    override fun find(ids: List<Long>) = ids.mapNotNull { rows[it]?.let(::row) }

    @Synchronized
    override fun delete(rows: List<Row>) = rows.forEach { r -> if (this.rows[r.id]?.dateMs == r.dateMs) this.rows.remove(r.id) }

    private fun within(thread: Long, bound: Bound) = rows.values.filter { it.id <= bound.id && it.dateMs <= bound.dateMs && (thread == 0L || it.threadId == thread) }

    @Synchronized
    override fun upTo(threadId: Long, bound: Bound, limit: Int) = within(threadId, bound).map { it.id }.reversed().take(limit)

    @Synchronized
    override fun deleteUpTo(threadId: Long, bound: Bound) = within(threadId, bound).forEach { rows.remove(it.id) }

    @Synchronized
    override fun markRead(threadId: Long, bound: Bound) = within(threadId, bound).forEach { if (it.box == SmsMessage.Box.INBOX) read(it.id) }

    @Synchronized
    override fun unreadUpTo(threadId: Long, bound: Bound) = within(threadId, bound).count { it.box == SmsMessage.Box.INBOX && !it.read }
}

/** The SIM phone: everything of :link that is not Android itself, with invented stores. Reached over loopback sockets for TCP and for GATT ([RadioBridge]). */
internal class RealSimPhone : AutoCloseable {
    private val directory = tempDir()
    private val clock = LinkClock { System.nanoTime() / 1_000_000 }
    private fun thread(name: String) = Executors.newSingleThreadScheduledExecutor { Thread(it, name).apply { isDaemon = true } }
    private val executor = thread("sim-hub")
    private val syncExecutor = thread("sim-sync")
    private val audioExecutor = thread("sim-audio")
    private val timers = thread("sim-timer")
    private fun after(ms: Long, action: () -> Unit) {
        executor.schedule(action, ms, TimeUnit.MILLISECONDS)
    }

    val inbox = Inbox()
    val callLog = FakeCallLog()
    val contacts = FakeContacts()
    val book = FakeBook(contacts, changed = { hub.onContactsChanged() })
    val mms = FakeMms()
    val sent = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** The next SendSms is sent, and its session ends before the answer. */
    @Volatile var loseNextAnswer = false
    private val sender = object : SmsSender {
        override fun resolveSubscription(subscriptionId: Int) = if (subscriptionId == 0) 1 else subscriptionId
        override fun partCount(subscriptionId: Int, body: String) = 1
        override fun send(token: Long, subscriptionId: Int, address: String, body: String) {
            sent += body
            if (loseNextAnswer) {
                loseNextAnswer = false
                server.controlSessions().forEach { it.close() }
            }
            if ("#fail" in body) return after(20) { hub.onPartSent(token, 0, 1, null) }
            val row = inbox.add(address, body, SmsMessage.Box.SENT)
            after(20) { hub.onPartSent(token, 0, 0, row) }
            after(60) { hub.onPartDelivered(token, 0, true) }
        }
    }
    /** What the phone itself was asked to do. */
    val done = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val phone = FakePhone(after = ::after, out = { done += it })
    val calls: CallCenter = CallCenter(phone, clock, System::currentTimeMillis, later = ::after, muteUplink = { id, on -> bridge.setMuted(id, on) }).also {
        phone.center = it
        it.onOwner = { id, peer -> bridge.onOwner(id, peer) }
    }

    /** On its thread, as Android reports. */
    fun <T> phone(action: FakePhone.() -> T): T = executor.submit<T> { phone.action() }.get()

    /** The sound of the phone call; the app's helper. */
    val sound = FakeSound()
    @Volatile var hasSound = true

    /** The call whose sound is joined to a connection. */
    @Volatile var carried: String? = null

    /** The silence and dark screen of this phone, as LinkRuntime joins them. */
    private val taken: TakenCall = TakenCall(::after) { sound }.also {
        calls.onTaking = it::taking
        calls.onNotTaken = it::failed
    }

    @Volatile var access = PhoneAccess.State.ON
    private val port = object : RowsPort {
        override val messages get() = access
        override val calls get() = PhoneAccess.State.ON
    }
    private val callRows = object : RowStore {
        override val hasAddress = true
        override val mayBeEmpty = true
        override val dropsFrom = 450
        private fun all() = callLog.rows(0, 0, 10_000).map { Row(it.id, it.dateMs, false, true, 0, it.address) }
        override fun each(row: (Row) -> Unit) = all().forEach(row)
        override fun find(ids: List<Long>) = all().filter { it.id in ids }
        override fun delete(rows: List<Row>) = rows.forEach { callLog.remove(it.id) }
        override fun upTo(threadId: Long, bound: Bound, limit: Int) = all().filter { it.id <= bound.id && it.dateMs <= bound.dateMs }.map { it.id }.take(limit)
        override fun deleteUpTo(threadId: Long, bound: Bound) = upTo(0, bound, 10_000).forEach { callLog.remove(it) }
        override fun markRead(threadId: Long, bound: Bound) = Unit
        override fun unreadUpTo(threadId: Long, bound: Bound) = 0
    }
    private fun later(ms: Long, action: () -> Unit) {
        PhoneSync.later(syncExecutor, ms, action)
    }

    private val paired = PairedKeyFile(File(directory, "paired"))
    private val sync = PhoneSync(
        syncExecutor, CallLogSync(callLog, MapWatermarks(), clock, later = ::later),
        ContactSync(
            contacts, AtomicTextFile(File(directory, "contacts")), MapWatermarks(), clock, later = ::later, newEpoch = { SecureRandom().nextLong() }, anyPaired = { paired.list().isNotEmpty() },
            limits = ContactSync.Limits(pushGapMs = 300, settleMs = 100, scanGapMs = 200),
        ),
        ContactSaver(book, AtomicTextFile(File(directory, "saved")), clock, edits = dev.simbridge.link.rows.WishMemory(AtomicTextFile(File(directory, "edits")))), MmsSync(mms, MapWatermarks(), clock, later = ::later),
        RowDesk(mapOf(RowKind.ROW_KIND_SMS to inbox, RowKind.ROW_KIND_CALL to callRows), { port }, { true }, AtomicTextFile(File(directory, "rows")), clock, ::later),
    )
    private val outgoing = OutgoingSms(sender, File(directory, "outgoing"))
    private val alarm = FakeAlarm(::after) { scheduled.onTime() }
    private val scheduled: ScheduledDesk = ScheduledDesk(outgoing, alarm, AtomicTextFile(File(directory, "scheduled")), clock, alarm::now, ::after)
    private val checkup = CheckupDesk({ FakeCheckup() }, clock, ::after)
    private val ring by lazy { RingDesk(ringer, clock, ::after) }
    private val blocks = BlockDesk(BlockBook(AtomicTextFile(File(directory, "blocks"))), { BlockState.Screening.ACTIVE }, phone::isEmergency, calls::isWithheld, alarm::now)

    /** The phone's settings, which it takes back by itself unless it hears from a phone again ([UndoingControls]). */
    val controls = UndoingControls(::after) { controlDesk.onChanged() }
    private val controlDesk: ControlDesk = ControlDesk({ controls }, AtomicTextFile(File(directory, "restarts")), clock, System::currentTimeMillis, ::after)
    val ringer = FakeRinger()
    val ussd = FakeUssd(::after)

    /** Of the hub's thread. */
    val notifications = FakeNotifications({ mirror }) {}
    private val mirror: MirrorDesk = MirrorDesk(notifications, "dev.simbridge", byteArrayOf(1), clock, ::after) { notifications.icon() }
    private val filesExecutor = thread("sim-files")
    private fun laterOnFiles(ms: Long, action: () -> Unit) {
        PhoneSync.later(filesExecutor, ms, action)
    }

    /** Android's Downloads. */
    val sink = FakeSink {}
    @Volatile var acceptFiles = true
    val files: FileCenter = FileCenter(
        IncomingFiles(File(directory, "files"), sink, clock, System::currentTimeMillis, ::laterOnFiles, { acceptFiles }) {},
        OutgoingFiles(File(directory, "files"), System::currentTimeMillis, ::laterOnFiles, { java.util.UUID.randomUUID().toString() }) {},
    )
    private val fileDesk = FileDesk(files.incoming, files.outgoing, mms, mirror.icons) { laterOnFiles(0, it) }

    /** On the files' thread, as the app does. */
    fun <T> onFiles(action: FileCenter.() -> T): T = filesExecutor.submit<T> { files.action() }.get()

    /** On the hub's thread. */
    fun notifications(vararg words: String) = onHub { notifications.command(words.toList()) }

    fun <T> onHub(action: () -> T): T = executor.submit<T> { action() }.get()

    @Volatile var battery = 80
    val hub: LinkHub = LinkHub(
        executor, inbox, IncomingSms(inbox, MapWatermarks()), outgoing,
        object : SimSource {
            override fun current(): SimList = SimList.newBuilder().addSims(Sim.newBuilder().setSubscriptionId(1).setDisplayName("One")).setDefaultSmsSubscriptionId(1).build()
        },
        object : DeviceStatusSource {
            override fun current(): DeviceStatus = DeviceStatus.newBuilder().setBatteryPercent(battery).build()
        },
        calls,
        object : LinkHub.Observer {
            override fun onCall(state: CallState) {
                taken.onCall(state)
                bridge.onCall(state)
            }

            override fun onSessions(byPeer: Map<String, Set<TransportKind>>) = taken.onSessions(byPeer.keys)
        },
        sync = sync, desks = listOf(ring, UssdDesk(ussd, clock, ::after), checkup, fileDesk, scheduled, blocks, mirror, controlDesk), rejectText = RejectText(calls, outgoing, phone::isEmergency, clock), blocks = blocks,
        elsewhere = ElsewhereDesk(inbox),
    )

    /** What it was told to unpair, and how its sessions ended. */
    val events = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val listener = object : LinkListener by hub {
        override fun onUnpaired(peerStaticKey: ByteArray) {
            events += "unpaired"
            hub.onUnpaired(peerStaticKey)
        }

        override fun onSessionOpened(session: ControlSession) {
            events += "opened ${session.kind}"
            hub.onSessionOpened(session)
        }

        override fun onSessionClosed(session: ControlSession, reason: CloseReason) {
            events += "closed ${session.kind} $reason"
            hub.onSessionClosed(session, reason)
        }

        override fun onResponse(session: ControlSession, envelope: Envelope) {
            events += "response ${envelope.payloadCase}"
            hub.onResponse(session, envelope)
        }
    }
    val bridge: AudioBridge = AudioBridge(
        audioExecutor, clock, port = { if (hasSound) sound else null },
        tellCarried = {
            carried = it
            executor.execute { taken.onCarried(it) }
        },
    )
    private val key = SoftwareKeyAgreement.generate()
    val deviceId = ByteArray(16).also(SecureRandom()::nextBytes)
    val secrets = PairingSecrets(clock)
    val server: LinkServer = LinkServer(key, paired, secrets, clock, EventSplit(listener, executor, bridge), eventExecutor = audioExecutor)
    private val timer = LinkTimer(server, timers)

    @Volatile var wifiAway = false
    /** Every connection over Wi-Fi, also those of sound. */
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
    private val tcp = TcpServer(server, LocalPeerPolicy(allowLoopback = true)) {
        if (wifiAway) throw IOException("away")
        sockets += it
    }
    val air = Air()
    val radio = RadioBridge(server, air)
    val tcpPort get() = tcp.port
    val txt = MdnsRegistration.create(deviceId).txt

    fun code(): String = secrets.open().let { PairUrl(key.publicKey, deviceId, it.secret, it.expiresAtUnixSeconds).build() }

    fun receive(address: String, body: String): Long = inbox.add(address, body).also { hub.onInboxChanged() }

    fun unpairAll() = paired.list().forEach {
        server.unpair(it.staticKey)
        hub.onUnpaired(it.staticKey)
    }

    val pairedCount get() = paired.list().size

    /** The ids that files are sent to. */
    val pairedIds get() = paired.list().map { it.id }

    fun cutWifi(away: Boolean) {
        wifiAway = away
        if (away) server.controlSessions().filter { it.kind == TransportKind.TCP }.forEach { it.close() }
    }

    /** The Wi-Fi is gone: what is open over it breaks, and nothing new connects. */
    fun loseWifi(away: Boolean) {
        cutWifi(away)
        if (away) sockets.toList().forEach { it.close() }
        sockets.clear()
    }

    init {
        // What the lines are when nothing happens.
        executor.execute { phone.start() }
    }

    fun addCall(type: CallLogEntry.Type, address: String = "+15550100", date: Long = System.currentTimeMillis()): Long = callLog.add(type, date, address).also { hub.onCallLogChanged() }

    override fun close() {
        tcp.close()
        radio.close()
        server.stop()
        timer.close()
        listOf(executor, syncExecutor, audioExecutor, timers, filesExecutor).forEach { it.shutdownNow() }
    }
}

/** Android's Bluetooth of the second phone, as sockets to [RadioBridge]. */
internal class BridgePort(private val sim: () -> RealSimPhone) : CentralPort {
    private class Link(val socket: Socket) {
        val out = DataOutputStream(socket.getOutputStream().buffered())

        @Synchronized
        fun send(op: Char, value: ByteArray) {
            out.writeByte(op.code)
            out.writeInt(value.size)
            out.write(value)
            out.flush()
        }
    }

    private lateinit var events: CentralPort.Events
    private val links = ConcurrentHashMap<Long, Link>()
    private var handles = 0L
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "radio").apply { isDaemon = true } }

    @Volatile private var scanning = false

    init {
        worker.scheduleWithFixedDelay({ if (scanning && !sim().radio.away) events.onFound(ADDRESS) }, 20, 50, TimeUnit.MILLISECONDS)
    }

    override fun power() = BlePower.ON
    override fun begin(events: CentralPort.Events) {
        this.events = events
    }

    override fun startScan(fast: Boolean): Boolean {
        scanning = true
        return true
    }

    override fun stopScan() {
        scanning = false
    }

    override fun open(address: String, direct: Boolean): Long {
        val handle = ++handles
        worker.execute {
            try {
                val link = Link(Socket(InetAddress.getByName("127.0.0.1"), sim().radio.gattPort))
                links[handle] = link
                Thread({ read(handle, link) }, "radio-read").apply { isDaemon = true }.start()
                events.onConnected(handle)
            } catch (_: IOException) {
                events.onDisconnected(handle, DisconnectReason.OTHER)
            }
        }
        return handle
    }

    private fun read(handle: Long, link: Link) {
        try {
            val input = DataInputStream(link.socket.getInputStream().buffered())
            while (true) {
                val op = input.readByte().toInt().toChar()
                val value = ByteArray(input.readInt()).also(input::readFully)
                if (op == 'w') events.onWritten(handle, value[0].toInt() == 1) else events.onNotified(handle, value)
            }
        } catch (_: IOException) {
            if (links.remove(handle) != null) events.onDisconnected(handle, DisconnectReason.REMOTE)
        }
    }

    override fun disconnect(handle: Long) {
        links[handle]?.socket?.close()
    }

    override fun close(handle: Long) {
        links.remove(handle)?.socket?.close()
    }

    private fun on(handle: Long, action: (Link) -> Unit): Boolean {
        val link = links[handle] ?: return false
        worker.execute {
            try {
                action(link)
            } catch (_: IOException) {
            }
        }
        return true
    }

    override fun requestMtu(handle: Long, mtu: Int) = on(handle) {
        it.send('M', byteArrayOf(0, 185.toByte()))
        events.onMtu(handle, 185, true)
    }

    override fun discover(handle: Long) = on(handle) { events.onDiscovered(handle, true) }
    override fun readInfo(handle: Long) = on(handle) { sim().radio.l2capPort.let { p -> events.onRead(handle, byteArrayOf(1, (p shr 8).toByte(), p.toByte()), true) } }
    override fun subscribe(handle: Long) = on(handle) {
        it.send('N', byteArrayOf(1))
        events.onSubscribed(handle, true)
    }

    override fun write(handle: Long, value: ByteArray) = on(handle) { it.send('W', value) }
    override fun readSignal(handle: Long) = on(handle) { events.onSignal(handle, -55, true) }
    override fun hurry(handle: Long, on: Boolean) = Unit
    override fun forgetServices(handle: Long) = Unit
    override fun openL2cap(address: String, psm: Int): ByteStream? {
        val socket = Socket(InetAddress.getByName("127.0.0.1"), psm)
        return object : ByteStream {
            override val input = socket.getInputStream()
            override val output = socket.getOutputStream()
            override val maxWrite = 1024
            override fun close() = socket.close()
        }
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:00:00:01"
    }
}

/** The second phone: everything of :remote that is not Android itself. */
internal class RealSecondPhone(val sim: RealSimPhone) : AutoCloseable {
    private val directory = tempDir()
    private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "second-link").apply { isDaemon = true } }
    private val loop = ThreadLoop(executor, { System.nanoTime() / 1_000_000 })

    /** What is advertised on the Wi-Fi. */
    val browser = object : WifiBrowser {
        lateinit var events: WifiBrowser.Events
        @Volatile var wifi = true
        override fun begin(events: WifiBrowser.Events) {
            this.events = events
            events.onPath(NetworkPath(wifi, names = listOf("home")))
        }

        override fun start() = events.onServices(listOf(WifiService("a", InetAddress.getByName("127.0.0.1"), sim.tcpPort, sim.txt)))
        override fun stop() = Unit
    }
    val book = PairingBook(AtomicTextFile(File(directory, "phones")))
    val keys = MemoryKeys()
    private val central = QueuedCentral(loop, BridgePort { sim }) { Thread(it).start() }
    private val client = LinkClient(loop, BleConnector(loop, central), WifiConnector(loop, browser, SocketOpener(loop, SocketMaker { Socket() })), book, keys)
    val link = RemoteLink(loop, client)

    /** Calls and sound as [dev.simbridge.remote.call.AndroidCalls] joins them, with Telecom and the hardware as fakes. */
    val system = FakeCallSystem { loop.post(it) }
    val hardware = ToneHardware()
    private val carrier = SoundCarrier(loop, link.ways)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "second-sound").apply { isDaemon = true } }
    val device = PumpDevice(loop, worker, hardware) { true }
    val audio = CallAudio(loop, carrier::open, device, link::setCallActive)
    private val remoteCalls = RemoteCalls(loop, link::ask, system, audio)
    val troubles = java.util.concurrent.CopyOnWriteArrayList<CallProblem>()

    @Volatile var calls = CallsState()
        private set
    private var over: TransportKind? = null

    /** From a screen. */
    fun touch(action: RemoteCalls.() -> Unit) = loop.post { remoteCalls.action() }

    private fun publish() {
        calls = CallsState.of(remoteCalls, carrier.sound, over, SoundOutputs()) { null }
    }

    private val syncExecutor = Executors.newSingleThreadScheduledExecutor { Thread(it, "second-sync").apply { isDaemon = true } }
    private val sql = JdbcSql(File(directory, "phone.db"))
    private val scope = CoroutineScope(syncExecutor.asCoroutineDispatcher() + SupervisorJob() + CoroutineExceptionHandler { _, e -> problems += e })
    val problems = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    val phone = RemotePhone(
        "test", scope, link, PhoneDb(sql, AesSeal(ByteArray(32)), EmptyCoroutineContext),
        timing = RemotePhone.Timing(
            MessageSync.Timing(confirmationMs = 3_000), RowSync.Timing(doubtMs = 200, settleMs = 100), ContactOutbox.Timing(busyMs = 300, failedMs = 300),
            controls = PhoneControls.Timing(proofMs = 300), files = FileTransfers.Timing(retryMs = 300, busyMs = 300),
        ),
        fileFolder = File(directory, "files"),
    )

    /** Android's Downloads here: what was stored, by name. */
    val shelf = ConcurrentHashMap<String, ByteArray>()

    init {
        phone.files.shelf = FileShelf { file, name, _ -> name.also { shelf[it] = file.readBytes() } }
        remoteCalls.onChange = ::publish
        remoteCalls.onProblem = { troubles += it }
        carrier.onSound = { publish() }
        link.onCall = { remoteCalls.receive(it.envelope, it.session) }
        link.onState = {
            over = it.activeKind
            remoteCalls.linkChanged(over)
            publish()
        }
        link.begin()
        link.start()
        scope.launch { link.messages.collect { phone.receive(it) } }
        scope.launch { link.state.collect { phone.sessionChanged(it.activeSession.takeUnless { _ -> it.pairing }) } }
    }

    fun <T> run(body: suspend () -> T): T = runBlocking { body() }

    fun pair() = run { link.pair(sim.code(), 20_000) }

    override fun close() {
        link.stop()
        executor.submit {}.get()
        run { phone.close(erase = false) }
        executor.shutdownNow()
        syncExecutor.shutdownNow()
        worker.shutdownNow()
    }
}
