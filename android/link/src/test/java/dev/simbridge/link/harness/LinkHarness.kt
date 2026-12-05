package dev.simbridge.link.harness

import dev.simbridge.link.EventSplit
import dev.simbridge.link.FakeStore
import dev.simbridge.link.LinkHub
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.PhoneSync
import dev.simbridge.link.audio.AudioBridge
import dev.simbridge.link.audio.AudioCodec
import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.link.audio.OpusCodec
import dev.simbridge.link.audio.OpusNative
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.block.BlockBook
import dev.simbridge.link.block.BlockDesk
import dev.simbridge.link.call.RejectText
import dev.simbridge.link.calllog.CallLogSync
import dev.simbridge.link.checkup.CheckupDesk
import dev.simbridge.link.controls.ControlDesk
import dev.simbridge.link.several.ElsewhereDesk
import dev.simbridge.link.contacts.ContactSaver
import dev.simbridge.link.contacts.ContactSync
import dev.simbridge.link.contacts.SavedNumber
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.files.FileCenter
import dev.simbridge.link.files.FileDesk
import dev.simbridge.link.files.IncomingFiles
import dev.simbridge.link.files.OutgoingFiles
import dev.simbridge.link.mirror.MirrorDesk
import dev.simbridge.link.mms.MmsSync
import dev.simbridge.link.ring.RingDesk
import dev.simbridge.link.scheduled.ScheduledDesk
import dev.simbridge.link.sharing.SharingDesk
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.sms.SmsSender
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.ussd.UssdDesk
import dev.simbridge.link.wifi.InterfaceAddress
import dev.simbridge.link.wifi.LocalPeerPolicy
import dev.simbridge.link.wifi.TcpServer
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.AudioSession
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkLimits
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTimer
import dev.simbridge.protocol.link.MdnsRegistration
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Sim
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.SimSignal
import dev.simbridge.protocol.v1.SmsMessage
import java.io.File
import java.io.IOException
import java.net.NetworkInterface
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The phone's side of the link on a Mac, over TCP: the real LinkServer, LinkHub, SMS queues and TcpServer with invented
 * messages. Never part of the app. Keys and pairings are new for every run and end with it, which is the only reason
 * why the pairing URL may be printed.
 *
 * Started by `harness.sh`; see `help`. Every output line is `NAME value`, so that a test can read it.
 */
internal class LinkHarness(
    private val lan: Boolean = false,
    private val echo: Boolean = false,
    private val autoPair: Boolean = false,
    private val limits: LinkLimits = LinkLimits(),
    /** Call log, contacts, internet sharing, ringing, USSD, check-up and controls; without it they are answered with UNSUPPORTED. */
    private val sync: Boolean = false,
    private val contactsPushMs: Long = 60_000,
    private val out: (String) -> Unit,
) : AutoCloseable {
    private val audioExecutor = Executors.newSingleThreadScheduledExecutor { Thread(it, "harness-audio").apply { isDaemon = true } }
    private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "harness-hub").apply { isDaemon = true } }
    private val syncExecutor = Executors.newSingleThreadScheduledExecutor { Thread(it, "harness-sync").apply { isDaemon = true } }
    private val timers = Executors.newSingleThreadScheduledExecutor { Thread(it, "harness-timer").apply { isDaemon = true } }
    private val directory: File = Files.createTempDirectory("simbridge-harness").toFile()
    private val clock = LinkClock { System.nanoTime() / 1_000_000 }
    private val key = SoftwareKeyAgreement.generate()
    private val deviceId = ByteArray(16).also(SecureRandom()::nextBytes)
    @Volatile private var paired = PairedKeyFile(File(directory, "paired"))
    private val secrets = PairingSecrets(clock)

    // Everything below is used on [executor] only.
    private val store = FakeStore()
    private var nextId = 1L
    private var battery = 80
    @Volatile private var audioReady = false
    private var audioReason = "not_connected"
    private var running: Running? = null

    /** Of the `call` command, which sends a CallState that no call stands behind. */
    private val rawSequences = HashMap<String, Long>()

    private val sender: SmsSender = object : SmsSender {
        override fun resolveSubscription(subscriptionId: Int) = (if (subscriptionId == 0) 1 else subscriptionId).takeIf { it in 1..2 }

        override fun partCount(subscriptionId: Int, body: String) = (body.length + PART - 1) / PART

        override fun send(token: Long, subscriptionId: Int, address: String, body: String) {
            val parts = partCount(subscriptionId, body)
            out("SEND subscription=$subscriptionId parts=$parts characters=${body.length}")
            if (FAIL in body) {
                after(SENT_MS) { hub.onPartSent(token, 0, 1, null) }
                return
            }
            val row = add(SmsMessage.Box.SENT, address, body)
            after(SENT_MS) { repeat(parts) { hub.onPartSent(token, it, 0, row) } }
            after(DELIVERED_MS) { repeat(parts) { hub.onPartDelivered(token, it, true) } }
            if (echo) after(ECHO_MS) { receive(address, body) }
        }
    }

    private class Running(val server: LinkServer, val timer: LinkTimer, val tcp: TcpServer, val radio: RadioBridge)

    private val phone = FakePhone(after = ::after, out = out)
    private val calls = CallCenter(phone, clock, System::currentTimeMillis, later = ::after).also {
        phone.center = it
        it.onOwner = { id, peer -> bridge.onOwner(id, peer) }
    }

    private val callLog = FakeCallLog()
    private val contacts = FakeContacts()
    private val book = FakeBook(contacts, changed = { hub.onContactsChanged() })
    private val sharing = FakeSharing(after = ::after, changed = { hub.onSharingChanged() }, out = out)
    private val ringer = FakeRinger(out)
    private val ring = RingDesk(ringer, clock, ::after)
    private val carrier = FakeUssd(::after, out)
    private val checkup = FakeCheckup(changed = { checkupDesk.onChanged() }, out = out)
    private val checkupDesk: CheckupDesk = CheckupDesk({ checkup }, clock, ::after)
    private val controls = FakeControls(::after, changed = { controlDesk.onChanged() }, out = out)
    private val controlDesk: ControlDesk = ControlDesk({ controls }, AtomicTextFile(File(directory, "restarts")), clock, System::currentTimeMillis, ::after)
    private val mms = FakeMms()
    private val phoneSync = if (!sync) null else PhoneSync(
        syncExecutor,
        CallLogSync(callLog, MapWatermarks(), clock, later = { ms, action -> PhoneSync.later(syncExecutor, ms, action) }),
        ContactSync(
            contacts, AtomicTextFile(File(directory, "contacts")), MapWatermarks(), clock,
            later = { ms, action -> PhoneSync.later(syncExecutor, ms, action) },
            newEpoch = { SecureRandom().nextLong() },
            anyPaired = { paired.list().isNotEmpty() },
            limits = ContactSync.Limits(pushGapMs = contactsPushMs, settleMs = minOf(5_000, contactsPushMs / 2), scanGapMs = minOf(10_000, contactsPushMs)),
        ),
        ContactSaver(book, AtomicTextFile(File(directory, "saved_contacts")), clock),
        MmsSync(mms, MapWatermarks(), clock, later = { ms, action -> PhoneSync.later(syncExecutor, ms, action) }),
    )

    private val outgoing = OutgoingSms(sender, File(directory, "outgoing"))
    private val alarm = FakeAlarm(::after) { scheduled.onTime() }
    private val scheduled: ScheduledDesk = ScheduledDesk(outgoing, alarm, AtomicTextFile(File(directory, "scheduled")), clock, alarm::now, ::after)
    private val screening = FakeScreening(changed = { blocks.onChanged() }, out = out)
    private val blocks: BlockDesk =
        BlockDesk(BlockBook(AtomicTextFile(File(directory, "blocks"))), { screening.state }, phone::isEmergency, calls::isWithheld, alarm::now)
    private val notifications = FakeNotifications({ mirror }, out)
    private val mirror: MirrorDesk = MirrorDesk(notifications, "dev.simbridge", byteArrayOf(1), clock, ::after) { notifications.icon() }
    private val filesExecutor = Executors.newSingleThreadScheduledExecutor { Thread(it, "harness-files").apply { isDaemon = true } }
    private val sink = FakeSink(out)
    private val sharer: FakeFiles = FakeFiles({ center }, { paired.list().map { it.id } }, sink, out)

    /** What was printed of the transfers last, without how far they are. */
    private var filesSeen = ""
    private val center: FileCenter = FileCenter(
        IncomingFiles(File(directory, "files"), sink, clock, System::currentTimeMillis, ::laterOnFiles, { sharer.auto }, ::onFilesChanged),
        OutgoingFiles(File(directory, "files"), System::currentTimeMillis, ::laterOnFiles, { UUID.randomUUID().toString() }, ::onFilesChanged),
    )
    private val fileDesk = FileDesk(center.incoming, center.outgoing, mms, mirror.icons) { laterOnFiles(0, it) }

    private fun laterOnFiles(ms: Long, action: () -> Unit) {
        PhoneSync.later(filesExecutor, ms, action)
    }

    private fun onFilesChanged() {
        val now = center.list().joinToString { "${it.incoming}${it.state}" }
        if (now != filesSeen) {
            filesSeen = now
            sharer.show()
        }
    }

    /** When each live call began, and how it was seen last. */
    private val begunCalls = HashMap<String, Pair<Long, CallState>>()

    private val hub: LinkHub = LinkHub(
        executor,
        store,
        IncomingSms(store, MapWatermarks()),
        outgoing,
        object : SimSource {
            override fun current() = sims()
        },
        object : DeviceStatusSource {
            override fun current() = status()
        },
        calls,
        object : LinkHub.Observer {
            override fun onCall(state: CallState) {
                bridge.onCall(state)
                if (sync) log(state)
            }
        },
        phoneSync,
        if (sync) SharingDesk({ sharing }, clock, later = ::after) else null,
        if (sync) listOf(ring, UssdDesk(carrier, clock, ::after), checkupDesk, fileDesk, scheduled, blocks, mirror, controlDesk) else emptyList(),
        if (sync) RejectText(calls, outgoing, phone::isEmergency, clock) else null,
        if (sync) blocks else null,
        if (sync) ElsewhereDesk(store) else null,
    )

    private var carried: String? = null
    private val sound = FakeSound()
    private val air = Air()

    /** `sound codec opus`: 0x01 on every transport and nothing else, to hear Opus without Bluetooth. */
    @Volatile private var opusOnly = false
    @Volatile private var wifiAway = false
    @Volatile private var radioAway = false
    private val bridge: AudioBridge = AudioBridge(
        audioExecutor, clock, port = { if (audioReady) sound else null },
        codecs = { if (opusOnly) AudioCodec.all.filter { it.id == OpusCodec.id }.map(::Everywhere) else AudioCodec.all },
        tellCarried = { callId -> onHub { carried = callId } },
        observer = { out("EVENT audio $it") },
    )

    private class Everywhere(codec: AudioCodec) : AudioCodec by codec {
        override val transports = setOf(TransportKind.TCP, TransportKind.L2CAP)
    }
    private val split: LinkListener by lazy { EventSplit(listener, executor, bridge) }

    /** Connections that did not begin with START or JOIN, which only tests of the connection itself do: what they send comes back. */
    private val plain = HashSet<AudioSession>()
    private val begun = HashSet<AudioSession>()
    private val audioSessions = HashSet<AudioSession>()

    /** Runs on the audio thread, in front of the bridge. */
    private val audioListener = object : LinkListener {
        override fun onAudioOpened(session: AudioSession) {
            out("EVENT audio opened ${session.kind}")
            synchronized(audioSessions) { audioSessions += session }
            split.onAudioOpened(session)
        }

        override fun onAudioFrame(session: AudioSession, frame: ByteArray) {
            if (begun.add(session) && AudioMessage.parse(frame).let { it !is AudioMessage.Start && it !is AudioMessage.Join }) plain += session
            if (session in plain) session.send(frame) else split.onAudioFrame(session, frame)
        }

        override fun onAudioClosed(session: AudioSession, reason: CloseReason) {
            out("EVENT audio closed ${session.kind} $reason")
            synchronized(audioSessions) { audioSessions -= session }
            plain -= session
            begun -= session
            split.onAudioClosed(session, reason)
        }
    }

    /** Prints what happens; the hub does the work. */
    private val listener = object : LinkListener by hub {
        override fun onPaired(peerStaticKey: ByteArray) {
            out("EVENT paired")
            hub.onPaired(peerStaticKey)
        }

        override fun onSessionOpened(session: ControlSession) {
            out("EVENT opened ${session.kind}")
            hub.onSessionOpened(session)
        }

        override fun onRequest(request: LinkRequest) {
            out("EVENT request ${request.envelope.payloadCase}")
            hub.onRequest(request)
        }

        override fun onResponse(session: ControlSession, envelope: Envelope) {
            out("EVENT response ${session.kind} ${envelope.payloadCase} ${envelope.inReplyTo}")
            hub.onResponse(session, envelope)
        }

        override fun onUnpaired(peerStaticKey: ByteArray) {
            out("EVENT unpaired-by-peer")
            hub.onUnpaired(peerStaticKey)
        }

        override fun onSessionClosed(session: ControlSession, reason: CloseReason) {
            out("EVENT closed ${session.kind} $reason")
            hub.onSessionClosed(session, reason)
        }

        override fun onConnectionClosed(kind: TransportKind, reason: CloseReason) {
            out("EVENT connection-ended $kind $reason")
            hub.onConnectionClosed(kind, reason)
        }
    }

    init {
        onHub {
            phone.start()
            for (i in 1..SEED) {
                add(
                    if (i % 3 == 0) SmsMessage.Box.SENT else SmsMessage.Box.INBOX,
                    if (i % 2 == 0) "+15550100" else "+15550101",
                    "Harness history $i",
                    System.currentTimeMillis() - (SEED - i + 1) * 3_600_000L,
                )
            }
            if (sync) seedBooks()
            listen()
            pair()
        }
        if (autoPair) timers.scheduleWithFixedDelay({ onHub(::renewPairing) }, 500, 500, TimeUnit.MILLISECONDS)
    }

    val port: Int get() = executor.submit<Int> { checkNotNull(running).tcp.port }.get()

    private fun listen() {
        val server = LinkServer(key, paired, secrets, clock, AudioFirst(), limits = limits, eventExecutor = audioExecutor)
        // Without --lan only this Mac may connect, also under its own network address.
        val policy = if (lan) LocalPeerPolicy(allowLoopback = true) else LocalPeerPolicy(allowLoopback = true, interfaces = ::ownAddressesOnly)
        val tcp = TcpServer(server, policy) { if (wifiAway) throw IOException("out of reach") }
        val now = Running(server, LinkTimer(server, timers), tcp, RadioBridge(server, air).apply { away = radioAway })
        running = now
        out("RADIO gatt=${now.radio.gattPort} l2cap=${now.radio.l2capPort}")
        out("PORT ${now.tcp.port}")
        val mdns = MdnsRegistration.create(deviceId)
        out("TXT ${mdns.txt.entries.joinToString(" ") { "${it.key}=${it.value}" }}")
        out("BONJOUR dns-sd -R ${mdns.instanceName} _simbridge._tcp local. ${now.tcp.port} ${mdns.txt.entries.joinToString(" ") { "${it.key}=${it.value}" }}")
    }

    private inner class AudioFirst : LinkListener by split {
        override fun onAudioOpened(session: AudioSession) = audioListener.onAudioOpened(session)
        override fun onAudioFrame(session: AudioSession, frame: ByteArray) = audioListener.onAudioFrame(session, frame)
        override fun onAudioClosed(session: AudioSession, reason: CloseReason) = audioListener.onAudioClosed(session, reason)
    }

    private fun stop() {
        val r = running ?: return
        running = null
        r.tcp.close()
        r.radio.close()
        r.server.stop()
        r.timer.close()
    }

    private fun pair() {
        val offer = secrets.open()
        out("PAIR_URL ${PairUrl(key.publicKey, deviceId, offer.secret, offer.expiresAtUnixSeconds).build()}")
    }

    private fun renewPairing() {
        val ended = secrets.endedBecause() ?: return
        if (ended != PairingSecrets.Ended.CLOSED) pair()
    }

    private fun add(box: SmsMessage.Box, address: String, body: String, date: Long = System.currentTimeMillis()): Long {
        val id = nextId++
        store.rows += SmsMessage.newBuilder().setId(id).setThreadId(if (address.endsWith("0")) 1 else 2).setAddress(address).setBody(body)
            .setDateMs(date).setBox(box).setSubscriptionId(1).setRead(box != SmsMessage.Box.INBOX).build()
        return id
    }

    private fun receive(address: String, body: String) = onHub {
        val id = add(SmsMessage.Box.INBOX, address, body)
        out("RECEIVED id=$id characters=${body.length}")
        hub.onInboxChanged()
    }

    private fun sims(): SimList = SimList.newBuilder()
        .addSims(Sim.newBuilder().setSubscriptionId(1).setSlotIndex(0).setDisplayName("Harness 1").setCarrierName("Test").setNumber("+15550001"))
        .addSims(Sim.newBuilder().setSubscriptionId(2).setSlotIndex(1).setDisplayName("Harness 2").setCarrierName("Test").setNumber("+15550002"))
        .setDefaultSmsSubscriptionId(1)
        .setDefaultVoiceSubscriptionId(1)
        .build()

    private fun status(): DeviceStatus = DeviceStatus.newBuilder()
        .setBatteryPercent(battery)
        .setCallAudioReady(audioReady)
        .setCallAudioUnavailableReason(if (audioReady) "" else audioReason)
        .addSignals(SimSignal.newBuilder().setSubscriptionId(1).setLevel(3).setNetworkType("LTE"))
        .build()

    private fun seedBooks() {
        val now = System.currentTimeMillis()
        val types = listOf(CallLogEntry.Type.INCOMING, CallLogEntry.Type.OUTGOING, CallLogEntry.Type.MISSED, CallLogEntry.Type.REJECTED, CallLogEntry.Type.BLOCKED)
        for (i in 1..LOGGED) {
            val type = types[i % types.size]
            val talked = if (type == CallLogEntry.Type.INCOMING || type == CallLogEntry.Type.OUTGOING) 10 * i else 0
            callLog.add(type, now - (LOGGED - i + 1) * 7_200_000L, if (i % 7 == 0) "" else "+1555010${i % 4}", talked, 1 + i % 2)
        }
        contacts.add("Harness One", "+15550100")
        contacts.add("مخاطب دوم", "(555) 010-1111", "+1 555 0101")
        contacts.change(contacts.add("Zoë 🙂 Third", "+15550102")) { it.photo = FakeContacts.jpeg() }
        contacts.add("Harness Short", "110")
        contacts.add("Harness Letters", "1-800-FLOWERS")
    }

    /** As Android does it: the row is written a moment after the call ended, with the time when the call began. */
    private fun log(state: CallState) {
        val (began, before) = begunCalls.getOrPut(state.callId) { System.currentTimeMillis() to state }
        if (state.state != CallState.State.ENDED) {
            begunCalls[state.callId] = began to state
            return
        }
        begunCalls.remove(state.callId)
        val talked = if (before.connectedAtMs == 0L) 0 else ((System.currentTimeMillis() - before.connectedAtMs) / 1_000).toInt()
        val type = when {
            !state.incoming -> CallLogEntry.Type.OUTGOING
            before.connectedAtMs != 0L -> CallLogEntry.Type.INCOMING
            state.endReason == CallState.EndReason.REJECTED -> CallLogEntry.Type.REJECTED
            else -> CallLogEntry.Type.MISSED
        }
        after(LOGGED_MS) { addCall(type, state.address, talked, state.subscriptionId, began) }
    }

    private fun addCall(type: CallLogEntry.Type, address: String, talked: Int, sim: Int, date: Long = System.currentTimeMillis()) {
        val id = callLog.add(type, date, address, talked, sim)
        out("LOGGED id=$id $type sim=$sim")
        hub.onCallLogChanged()
    }

    private fun logCommand(words: List<String>) {
        when (val name = words.getOrNull(0)) {
            null -> Unit
            "denied", "allowed" -> callLog.denied = name == "denied"
            "many" -> {
                val now = System.currentTimeMillis()
                val n = words.getOrNull(1)?.toIntOrNull() ?: 100
                repeat(n) { callLog.add(CallLogEntry.Type.OUTGOING, now - (n - it) * 60_000L, "+15550199", 5) }
                hub.onCallLogChanged()
            }
            "remove" -> callLog.remove(words.getOrNull(1)?.toLongOrNull() ?: 0)
            else -> {
                val type = LOG_TYPES.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return out("HELP $HELP")
                val sim = words.getOrNull(1)?.toIntOrNull() ?: 1
                val number = words.getOrElse(2) { "+15550100" }.takeIf { it != "withheld" }.orEmpty()
                addCall(type, number, words.getOrNull(3)?.toIntOrNull() ?: 0, sim)
            }
        }
        out("LOG rows=${callLog.count()} permission=${if (callLog.denied) "denied" else "allowed"}")
    }

    private fun contactCommand(words: List<String>) {
        val id = words.getOrNull(1)?.toLongOrNull() ?: 0
        val text = words.drop(2).joinToString(" ")
        val done = when (words.getOrNull(0)) {
            null -> true
            "add" -> contacts.add(text, words.getOrElse(1) { "+15550100" }) > 0
            "many" -> {
                repeat(id.toInt()) { n -> contacts.add("Harness Many $n", "+1666%07d".format(n)) }
                true
            }
            "name" -> contacts.change(id) { it.name = text }
            "number" -> contacts.change(id) { it.numbers = text.split(' ').filter(String::isNotEmpty).map { n -> SavedNumber(n, "", "Mobile") } }
            "photo" -> contacts.change(id) { p -> p.photo = text.toIntOrNull()?.let { FakeContacts.jpeg(bytes = it) } }
            "remove" -> contacts.remove(id)
            "merge" -> contacts.merge(id, words.getOrNull(2)?.toLongOrNull() ?: 0)
            "denied" -> true.also { contacts.denied = true }
            "allowed" -> true.also { contacts.denied = false }
            "save" -> true.also { // what happens to the next SaveContact
                book.denied = words.getOrNull(1) == "denied"
                book.broken = words.getOrNull(1) == "broken"
                // The contact is made, but the iPhone never hears of it.
                book.afterCreate = if (words.getOrNull(1) == "lost") {
                    {
                        book.afterCreate = {}
                        running?.server?.controlSessions()?.forEach { it.close() }
                        throw IllegalStateException("harness")
                    }
                } else {
                    {}
                }
            }
            else -> return out("HELP $HELP")
        }
        out(
            "CONTACTS count=${contacts.count()} newest=${contacts.newest()} permission=${if (contacts.denied) "denied" else "allowed"}" +
                if (done) "" else " no-such-contact",
        )
        hub.onContactsChanged()
    }

    /** One line as typed. False to stop. */
    fun command(line: String): Boolean {
        val name = line.trim().substringBefore(' ')
        val value = line.trim().substringAfter(' ', "")
        when (name) {
            "" -> Unit
            "sms" -> receive("+15550100", value.ifEmpty { "Harness message" })
            "burst" -> (1..(value.toIntOrNull() ?: 20)).forEach { receive("+15550101", "Harness burst $it") }
            "big" -> receive("+15550100", "پ".repeat(value.toIntOrNull() ?: 10_000))
            "rows" -> onHub {
                val (count, size) = value.split(' ').map(String::toInt)
                repeat(count) { add(SmsMessage.Box.SENT, "+15550100", "x".repeat(size), 1_000L * (it + 1)) }
                out("ROWS $count")
            }
            "delete" -> onHub { // The newest message is deleted; the next one gets its id, as SQLite does it.
                val newest = store.rows.filter { it.box == SmsMessage.Box.INBOX }.maxByOrNull { it.id } ?: return@onHub
                store.rows.remove(newest)
                nextId = newest.id
                out("DELETED id=${newest.id}")
                hub.onInboxChanged()
            }
            "call" -> onHub {
                val (id, state) = value.split(' ')
                calls.onChanged(CallState.newBuilder().setCallId(id).setState(CallState.State.valueOf(state)).setAddress("+15550100")
                    .setIncoming(true).setSequence(rawSequences.merge(id, 1L, Long::plus)!!).build())
                out("CALL $state")
            }
            "here" -> onHub { // "Continue on this phone"
                out("HERE ${carried != null}")
                carried?.let(calls::continueHere)
            }
            "ring", "dial", "answer", "decline", "hangup", "end", "hold", "unhold", "calls" -> onHub { callCommand(name, value) }
            "log" -> onHub { logCommand(value.split(' ').filter(String::isNotEmpty)) }
            "contact" -> onHub { contactCommand(value.split(' ').filter(String::isNotEmpty)) }
            "find" -> onHub {
                val words = value.split(' ').filter(String::isNotEmpty)
                if (words.firstOrNull() == "touch") ring.onTouched()
                ringer.command(words)
            }
            "ussd" -> onHub { carrier.command(value.split(' ').filter(String::isNotEmpty)) }
            "mms" -> syncExecutor.execute { logged { mmsCommand(value.split(' ').filter(String::isNotEmpty)) } }
            "file" -> filesExecutor.execute { logged { sharer.command(value.split(' ').filter(String::isNotEmpty)) } }
            "scheduled" -> onHub { scheduledCommand(value.split(' ').filter(String::isNotEmpty)) }
            "block" -> onHub { if (value == "emergency") blocks.onEmergency() else screening.command(value.split(' ').filter(String::isNotEmpty)) }
            "mirror" -> onHub { notifications.command(value.split(' ').filter(String::isNotEmpty)) }
            "control" -> onHub { controls.command(value.split(' ').filter(String::isNotEmpty)) }
            "checkup" -> onHub { checkup.command(value.split(' ').filter(String::isNotEmpty)) }
            "sharing" -> onHub { sharing.command(value.split(' ').filter(String::isNotEmpty)) }
            "envelope" -> onHub { // Exactly these bytes, also with a request_id that no real phone would send.
                val kind = value.substringBefore(' ')
                val hex = value.substringAfter(' ', "")
                val bytes = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
                val sent = running?.server?.controlSessions()?.filter { it.kind.name == kind }?.map { it.sendRaw(Envelope.parseFrom(bytes)) }
                out("ENVELOPE ${sent?.size ?: 0}")
            }
            "battery" -> onHub {
                battery = value.toIntOrNull()?.coerceIn(0, 100) ?: battery
                hub.onDeviceChanged()
            }
            "audio" -> onHub {
                audioReady = value == "on"
                audioReason = value.substringAfter(' ', "not_connected")
                hub.onDeviceChanged()
            }
            "sound" -> when (value) {
                "echo" -> sound.mode = FakeSound.Mode.ECHO
                "tone" -> sound.mode = FakeSound.Mode.TONE
                "silence" -> sound.mode = FakeSound.Mode.SILENCE
                "fail" -> sound.fail()
                "fast" -> sound.fast = true
                "codec opus", "codec pcm" -> {
                    opusOnly = value == "codec opus"
                    out("CODEC ${if (opusOnly) "opus everywhere" else "pcm on TCP, opus on L2CAP"}${if (OpusNative.available) "" else " (no libopus)"}")
                }
                "pieces 1", "pieces 3" -> sound.pieces = value.last().digitToInt()
                else -> audioExecutor.execute {
                    val s = bridge.stats()
                    val (undecodable, skipped) = bridge.lost()
                    out("SOUND out=${sound.sent} in=${sound.received} level=${sound.level()} played=${s?.played ?: 0} concealed=${s?.concealed ?: 0} " +
                        "late=${s?.late ?: 0} dropped=${s?.dropped ?: 0} held=${s?.held ?: 0} target=${s?.target ?: 0} " +
                        "undecodable=$undecodable skipped=$skipped")
                }
            }
            "radio" -> onHub {
                val words = value.split(' ')
                val number = words.last().toLongOrNull() ?: 0
                when (words[0]) {
                    "off" -> air.bytes = 0
                    "stall" -> air.stall(number)
                    else -> {
                        air.bytes = words[0].toIntOrNull() ?: 0
                        if (words.size > 1) air.intervalMs = number.coerceAtLeast(1)
                    }
                }
                out("AIR bytes=${air.bytes} interval=${air.intervalMs}")
            }
            "cut", "mend" -> onHub { reach(value, name == "cut") }
            "pair" -> onHub(::pair)
            "unpair" -> onHub {
                paired.list().forEach {
                    running?.server?.unpair(it.staticKey)
                    hub.onUnpaired(it.staticKey)
                }
                out("EVENT unpaired")
            }
            "drop" -> onHub { running?.server?.controlSessions()?.forEach { it.close() } }
            "restart" -> onHub {
                stop()
                paired = PairedKeyFile(File(directory, "paired")) // what is on disk counts
                listen()
            }
            "status" -> onHub { out("STATUS sessions=${running?.server?.controlSessions()?.size ?: 0} paired=${paired.list().size}") }
            "quit" -> return false
            else -> out("HELP $HELP")
        }
        return true
    }

    private fun mmsCommand(words: List<String>) {
        val now = System.currentTimeMillis() / 1_000
        when (words.getOrNull(0)) {
            "denied", "allowed" -> mms.denied = words[0] == "denied"
            "clear" -> mms.clear()
            "group" -> mms.add(dateS = now, group = true, text = "Harness group text", parts = 0)
            "text" -> mms.add(dateS = now, parts = 0, text = words.drop(1).joinToString(" ").ifEmpty { "Harness MMS text" })
            "pending" -> mms.add(dateS = now, downloaded = false)
            "size" -> mms.picture = ByteArray(words.getOrNull(1)?.toIntOrNull() ?: 90_000) { (it * 7).toByte() }
            "many" -> repeat(words.getOrNull(1)?.toIntOrNull() ?: 20) { mms.add(dateS = now - 60L * it, parts = it % 3) }
            else -> mms.add(dateS = now, parts = words.getOrNull(0)?.toIntOrNull() ?: 1)
        }
        out("MMS rows=${if (mms.denied) "denied" else mms.rows(0, 0, 10_000).size.toString()}")
        hub.onMmsChanged()
    }

    private fun scheduledCommand(words: List<String>) {
        when (words.getOrNull(0)) {
            "skip" -> {
                alarm.skewMs += (words.getOrNull(1)?.toLongOrNull() ?: 60) * 1_000
                scheduled.onTime()
            }
            "exact" -> alarm.exact = words.getOrNull(1) != "off"
        }
        out("SCHEDULED waiting=${scheduled.waiting} exact=${alarm.exact}")
    }

    /** A transport is out of reach, or is back. */
    private fun reach(transport: String, away: Boolean) {
        when (transport) {
            "wifi" -> {
                wifiAway = away
                if (away) {
                    running?.server?.controlSessions()?.filter { it.kind == TransportKind.TCP }?.forEach { it.close() }
                    synchronized(audioSessions) { audioSessions.filter { it.kind == TransportKind.TCP } }.forEach { it.close() }
                }
            }
            "ble" -> {
                radioAway = away
                running?.radio?.away = away
            }
            else -> return out("HELP $HELP")
        }
        out("REACH wifi=${!wifiAway} ble=${!radioAway}")
    }

    /** Something happens on the phone, or on the other side of a call. */
    private fun callCommand(name: String, value: String) {
        val words = value.split(' ').filter(String::isNotEmpty)
        val n = words.getOrNull(0)?.toIntOrNull()
        when (name) {
            "ring" -> phone.ring(n ?: 1, words.getOrElse(1) { "+15550100" }.takeIf { it != "withheld" }.orEmpty())
            "dial" -> phone.dial(n ?: 1, words.getOrElse(1) { "+15550101" })
            "answer" -> phone.connect(n ?: 0)
            "decline" -> phone.finish(n ?: 0, CallState.EndReason.REJECTED)
            "hangup" -> phone.finish(n ?: 0, CallState.EndReason.REMOTE)
            "end" -> phone.finish(n ?: 0, CallState.EndReason.LOCAL)
            "hold" -> phone.hold(n ?: 0, true)
            "unhold" -> phone.hold(n ?: 0, false)
            "calls" -> {
                when (value) {
                    "full" -> { phone.full = true; phone.allowed = true }
                    "public" -> { phone.full = false; phone.allowed = true }
                    "denied" -> { phone.full = false; phone.allowed = false }
                }
                out("CALLS ${calls.snapshot().callsList.joinToString(" ") { "${it.state}/${it.sequence}" }}")
            }
        }
    }

    private fun after(ms: Long, action: () -> Unit) {
        executor.schedule({ logged(action) }, ms, TimeUnit.MILLISECONDS)
    }

    private fun onHub(action: () -> Unit) {
        executor.execute { logged(action) }
    }

    private fun logged(action: () -> Unit) = try {
        action()
    } catch (e: Exception) {
        out("ERROR ${e.javaClass.simpleName}")
    }

    override fun close() {
        try {
            executor.submit(::stop).get(5, TimeUnit.SECONDS)
        } finally {
            timers.shutdownNow()
            audioExecutor.shutdownNow()
            syncExecutor.shutdownNow()
            filesExecutor.shutdownNow()
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    companion object {
        const val HELP = "sms [text] | burst [n] | big [n] | rows <n> <size> | delete | call <id> <state> | " +
            "ring [sim] [number|withheld] | dial [sim] [number] | answer|decline|hangup|end|hold|unhold [n] | calls [full|public|denied] | here | envelope <kind> <hex> | " +
            "log [missed|incoming|outgoing|rejected|blocked [sim] [number|withheld] [seconds]] | log many <n> | log remove <id> | log denied|allowed | " +
            "contact [add <number> <name> | many <n> | name <id> <name> | number <id> <numbers> | photo <id> [bytes] | remove <id> | merge <id> <id> | " +
            "denied | allowed | save allowed|denied|broken|lost] | sharing [on|off|clients <n>|next works|carrier|wifi|not-allowed|never|internet none|mobile|other|" +
            "server on|off|unsupported|network known|unknown|ends <seconds>] | find touch|key|silent on|off|fails on|off | " +
            "ussd next answer|refused|no-service|never|text <text>|late|allowed|denied|unsupported on|off | checkup <check> <severity> [reason] [value] | control allow on|off|next works|fails|value <control> <n>|reason <control> [reason]|undone <control> | " +
            "mms [pictures]|group|text [text]|pending|many <n>|size <bytes>|clear|denied|allowed | file [send <bytes> [name]|accept|refuse|cancel|auto on|off|full on|off|broken on|off] | " +
            "scheduled [skip <seconds>|exact on|off] | block [active|not-allowed|unavailable|emergency] | mirror [on|off|allowed|denied|app <name> on|off|codes <name> on|off|post <app> [text]|code <app>|remove] | battery <0-100> | audio on|off [reason] | sound [echo|tone|silence|fail|fast|pieces 1|pieces 3|codec opus|codec pcm] | radio <bytes> [ms]|off|stall <ms> | cut|mend wifi|ble | pair | unpair | drop | restart | status | quit"
        const val FAIL = "#fail"
        private const val PART = 160
        private const val SEED = 45
        private const val LOGGED = 12
        private const val LOGGED_MS = 200L
        private val LOG_TYPES = CallLogEntry.Type.values().filter { it != CallLogEntry.Type.UNRECOGNIZED && it != CallLogEntry.Type.TYPE_UNSPECIFIED }
        private const val SENT_MS = 300L
        private const val DELIVERED_MS = 800L
        private const val ECHO_MS = 1_200L

        private fun ownAddressesOnly(): List<InterfaceAddress> = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }.flatMap { nif ->
            nif.interfaceAddresses.map { InterfaceAddress(it.address, it.address.address.size * 8, nif.isLoopback, nif.isPointToPoint) }
        }
    }
}

/**
 * See [LinkHarness]. Options: `--lan --echo --auto-pair --sync --minutes N` (default 60), and for tests with shortened times
 * `--ping-ms N --idle-ms N --handshake-ms N --contacts-ms N` (between two pushes of contacts).
 */
fun main(args: Array<String>) {
    val flags = setOf("--lan", "--echo", "--auto-pair", "--sync")
    val numbers = linkedMapOf("--minutes" to 60L, "--ping-ms" to 15_000L, "--idle-ms" to 45_000L, "--handshake-ms" to 10_000L, "--contacts-ms" to 60_000L)
    var i = 0
    while (i < args.size) {
        val number = if (args[i] in numbers) args.getOrNull(i + 1)?.toLongOrNull()?.takeIf { it > 0 } else null
        if (number != null) numbers[args[i++]] = number
        else if (args[i] !in flags) {
            System.err.println("options: ${flags.joinToString(" ")} ${numbers.keys.joinToString(" ") { "$it N" }}")
            exitProcess(2)
        }
        i++
    }
    val minutes = numbers.getValue("--minutes").coerceAtMost(600)
    val limits = LinkLimits(
        pingIntervalMs = numbers.getValue("--ping-ms"),
        idleTimeoutMs = numbers.getValue("--idle-ms"),
        handshakeTimeoutMs = numbers.getValue("--handshake-ms"),
    )
    val harness = LinkHarness("--lan" in args, "--echo" in args, "--auto-pair" in args, limits, "--sync" in args, numbers.getValue("--contacts-ms")) {
        synchronized(System.out) {
            println(it)
            System.out.flush()
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread(harness::close))
    println("HELP ${LinkHarness.HELP}; a sent message with ${LinkHarness.FAIL} fails")
    // Without a terminal (stdin closed) it runs until the time is over or it is killed.
    Thread({
        while (true) if (!harness.command(readLine() ?: break)) exitProcess(0)
    }, "harness-stdin").apply { isDaemon = true }.start()
    Thread.sleep(TimeUnit.MINUTES.toMillis(minutes))
    exitProcess(0)
}
