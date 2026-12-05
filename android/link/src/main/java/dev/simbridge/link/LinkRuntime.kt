package dev.simbridge.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import dev.simbridge.link.audio.AudioBridge
import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.audio.SoundMeter
import dev.simbridge.link.ble.BleTransport
import dev.simbridge.link.ble.RecentCentrals
import dev.simbridge.link.block.BlockDesk
import dev.simbridge.link.block.ScreeningService
import dev.simbridge.link.call.AndroidCallControl
import dev.simbridge.link.call.AndroidCallLines
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.call.TakenCall
import dev.simbridge.link.several.ElsewhereDesk
import dev.simbridge.link.call.RejectText
import dev.simbridge.link.calllog.AndroidCallLogStore
import dev.simbridge.link.calllog.CallLogSync
import dev.simbridge.link.checkup.CheckupDesk
import dev.simbridge.link.checkup.CheckupPort
import dev.simbridge.link.checkup.ReportDesk
import dev.simbridge.link.checkup.SoundTestDesk
import dev.simbridge.link.contacts.AndroidContactBook
import dev.simbridge.link.contacts.AndroidContactSource
import dev.simbridge.link.contacts.ContactSaver
import dev.simbridge.link.contacts.ContactSync
import dev.simbridge.link.controls.ControlDesk
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.link.device.AndroidDeviceStatusSource
import dev.simbridge.link.device.AndroidSimSource
import dev.simbridge.link.device.SimChanges
import dev.simbridge.link.device.CallAudioState
import dev.simbridge.link.files.AndroidFileSink
import dev.simbridge.link.files.FileCenter
import dev.simbridge.link.files.FileDesk
import dev.simbridge.link.files.FilesNotice
import dev.simbridge.link.files.IncomingFiles
import dev.simbridge.link.files.OutgoingFiles
import dev.simbridge.link.history.HistoryListener
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.key.StaticKeys
import dev.simbridge.link.mirror.MirrorDesk
import dev.simbridge.link.mirror.MirrorService
import dev.simbridge.link.mirror.MirrorSettings
import dev.simbridge.link.mms.AndroidMmsStore
import dev.simbridge.link.mms.MmsSync
import dev.simbridge.link.power.AwakeExecutor
import dev.simbridge.link.ring.AndroidRinger
import dev.simbridge.link.ring.RingDesk
import dev.simbridge.link.rows.AndroidRows
import dev.simbridge.link.rows.RowDesk
import dev.simbridge.link.rows.RowsPort
import dev.simbridge.link.rows.WishMemory
import dev.simbridge.link.scheduled.AndroidSendAlarm
import dev.simbridge.link.scheduled.ScheduledDesk
import dev.simbridge.link.sharing.SharingDesk
import dev.simbridge.link.sharing.SharingPort
import dev.simbridge.link.silence.AndroidSilenceNotice
import dev.simbridge.link.silence.SilenceNotice
import dev.simbridge.link.sms.AndroidSmsSender
import dev.simbridge.link.sms.AndroidSmsStore
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.Identity
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.store.PreferenceWatermarks
import dev.simbridge.link.ussd.AndroidUssd
import dev.simbridge.link.ussd.UssdDesk
import dev.simbridge.link.wifi.LocalPeerPolicy
import dev.simbridge.link.wifi.NsdPublisher
import dev.simbridge.link.wifi.TcpServer
import dev.simbridge.link.wifi.UserTimeout
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTimer
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.FileState
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Everything of the link in one process. Creating it touches the Keystore and the disk: not on the main thread. */
internal class LinkRuntime(
    private val context: Context,
    audio: CallAudioState,
    audioPort: () -> CallAudioPort?,
    sharing: () -> SharingPort?,
    checkup: () -> CheckupPort?,
    controls: () -> ControlsPort?,
    rows: () -> RowsPort?,
    private val states: LinkStates,
    private val power: LinkPower,
) {
    /** Runs on in deep sleep; LinkServer says what it is for. */
    private val clock = LinkClock { SystemClock.elapsedRealtime() }
    private val awakeClock = LinkClock { SystemClock.uptimeMillis() }
    private val directory = File(context.noBackupFilesDir, "simbridge_link").apply { mkdirs() }
    /** Looks for an SMS (5 s) and dialled tones (16 s) must not be stretched by sleep. */
    private val hubExecutor = AwakeExecutor(
        Executors.newSingleThreadScheduledExecutor { Thread(it, "simbridge-hub").apply { isDaemon = true } }, power.awake, maxHeldDelayMs = 20_000,
    )

    /** Reads contacts and the call log, which may take long, at low priority. */
    private val syncThread = Executors.newSingleThreadScheduledExecutor { action ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                action.run()
            },
            "simbridge-sync",
        ).apply { isDaemon = true }
    }

    /** The row of a call that just ended (6 s) must not wait for the next wake-up; changed contacts may. */
    private val syncExecutor = AwakeExecutor(syncThread, power.awake, maxHeldDelayMs = 6_000)
    private val contactsExecutor = AwakeExecutor(syncThread, power.awake, maxHeldDelayMs = 0)

    /** Delivers the link's events and runs call audio; must never wait for anything. */
    private val audioExecutor = Executors.newSingleThreadScheduledExecutor { action ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                action.run()
            },
            "simbridge-audio",
        ).apply { isDaemon = true }
    }
    private val audioBridge: AudioBridge = AudioBridge(
        audioExecutor, clock, port = { if (audio.unavailableReason() == null) audioPort() else null },
        tellSilence = { silence ->
            onHub {
                calls.onSilence(silence)
                silenceNotice.onSilence(silence.mic || silence.ear)
            }
        },
        tellCarried = { callId ->
            onHub {
                carried = callId
                takenCall.onCarried(callId)
            }
        },
        meters = { SimBridgeLink.soundNumbers?.let { SoundMeter("link", out = it) } },
    )

    val paired = PairedKeyFile(File(directory, "paired"))
    val secrets = PairingSecrets(clock)
    private val identity = Identity.load(File(directory, "identity"), StaticKeys(AtomicTextFile(File(directory, "static_key"))), paired)
    private val store = AndroidSmsStore(context)
    private val calls: CallCenter = CallCenter(
        AndroidCallControl(context), clock, System::currentTimeMillis,
        ::laterOnHub,
        muteUplink = audioBridge::setMuted,
    )
    private val takenCall: TakenCall = TakenCall(::laterOnHub, audioPort).also {
        calls.onTaking = it::taking
        calls.onNotTaken = it::failed
        calls.onOwner = audioBridge::onOwner
    }
    private val callLog = AndroidCallLogStore(context)
    private val contacts = AndroidContactSource(context)
    private val sims = AndroidSimSource(context)
    private val mmsStore = AndroidMmsStore(context, sims)
    private val book = AndroidContactBook(context, contacts)
    private val sync = PhoneSync(
        syncExecutor,
        CallLogSync(callLog, PreferenceWatermarks(context, "simbridge_link_calllog"), clock, ::laterOnSync, onResend = ::noteResend),
        ContactSync(
            contacts, AtomicTextFile(File(directory, "contacts")), PreferenceWatermarks(context, "simbridge_link_contacts"), clock,
            later = { delayMs, action -> PhoneSync.later(contactsExecutor, delayMs, action) },
            newEpoch = { SecureRandom().nextLong() },
            anyPaired = { paired.list().isNotEmpty() },
        ),
        ContactSaver(book, AtomicTextFile(File(directory, "saved_contacts")), clock, edits = WishMemory(AtomicTextFile(File(directory, "edited_contacts")))),
        MmsSync(mmsStore, PreferenceWatermarks(context, "simbridge_link_mms"), clock, ::laterOnSync, onResend = ::noteResend),
        RowDesk(AndroidRows.all(context), rows, book::mayWrite, AtomicTextFile(File(directory, "deleted_rows")), clock, ::laterOnSync),
    )
    private val sharingDesk = SharingDesk(sharing, clock, ::laterOnHub)
    private val ring = RingDesk(AndroidRinger(context, directory).apply { recover() }, clock, ::laterOnHub)
    private val silenceNotice: SilenceNotice = SilenceNotice(AndroidSilenceNotice(context).apply { hide() }, ::laterOnHub)

    /** The call whose sound an iPhone has now. On the hub's thread. */
    private var carried: String? = null
    private val ussd = UssdDesk(AndroidUssd(context, ::onHub), clock, ::laterOnHub)
    private val checkupDesk = CheckupDesk(checkup, clock, ::laterOnHub)
    private val controlDesk = ControlDesk(controls, AtomicTextFile(File(directory, "restarts")), clock, System::currentTimeMillis, ::laterOnHub)
    private val outgoing = OutgoingSms(AndroidSmsSender(context), File(directory, "outgoing"), onResend = ::noteResend)
    private val control = AndroidCallControl(context)
    private val scheduled: ScheduledDesk = ScheduledDesk(
        outgoing, AndroidSendAlarm(context), AtomicTextFile(File(directory, "scheduled")), clock, System::currentTimeMillis, ::laterOnHub,
    ) { noteScheduled() }
    private val blocks: BlockDesk = BlockDesk(
        SimBridgeLink.blocks(context), { ScreeningService.state(context) }, control::isEmergency, calls::isWithheld, System::currentTimeMillis,
    ) { noteBlocks() }
    private val mirror = MirrorDesk(
        MirrorSettings(context), context.packageName, ByteArray(16).also(SecureRandom()::nextBytes), clock, ::laterOnHub,
    ) { MirrorService.icon(context, it) }

    /** Reads and writes files; a disk may be slow. */
    private val filesThread = Executors.newSingleThreadScheduledExecutor { action ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                action.run()
            },
            "simbridge-files",
        ).apply { isDaemon = true }
    }
    private val filesExecutor = AwakeExecutor(filesThread, power.awake, maxHeldDelayMs = 0)
    private val filesNotice = FilesNotice(context)
    val files: FileCenter = File(directory, "files").let { place ->
        FileCenter(
            IncomingFiles(
                place, AndroidFileSink(context), clock, System::currentTimeMillis, ::laterOnFiles, acceptAll = { SimBridgeLink.acceptsAllFiles(context) }, onChanged = { noteFiles() },
            ),
            OutgoingFiles(place, System::currentTimeMillis, ::laterOnFiles, { UUID.randomUUID().toString() }) { noteFiles() },
        )
    }
    private val fileDesk = FileDesk(files.incoming, files.outgoing, mmsStore.Parts(), mirror.icons, ::onFiles)
    val hub = LinkHub(
        hubExecutor,
        store,
        IncomingSms(store, PreferenceWatermarks(context, "simbridge_link_sms"), onResend = ::noteResend),
        outgoing,
        sims,
        AndroidDeviceStatusSource(context, audio),
        calls,
        object : LinkHub.Observer {
            override fun onSessions(byPeer: Map<String, Set<TransportKind>>) {
                states.update { it.copy(connections = byPeer) }
                takenCall.onSessions(byPeer.keys)
            }

            override fun onConnectionEnded(kind: TransportKind, reason: CloseReason) =
                states.update { it.copy(lastEnd = LinkState.End(kind, reason)) }

            override fun onCall(state: CallState) {
                takenCall.onCall(state)
                audioBridge.onCall(state)
                if (state.callId == carried && (state.state == CallState.State.ENDED || state.onPhone)) silenceNotice.end()
            }

            override fun onSoundExpected() {
                audioPort()?.prepare() // also when it is not ready: then this phone says so
            }
        },
        sync,
        sharingDesk,
        listOf(
            ring, ussd, checkupDesk, fileDesk, scheduled, blocks, mirror, controlDesk, SoundTestDesk { SimBridgeLink.soundTest }, ReportDesk({ SimBridgeLink.report }, ::onHub),
        ),
        RejectText(calls, outgoing, control::isEmergency, clock),
        blocks,
        ElsewhereDesk(store),
    )

    init {
        onFiles { noteFiles() }
        hub.onDesk {
            noteBlocks()
            noteScheduled()
        }
    }

    // On the files' thread: what was shown of them last, and when.
    private var filesShown = emptyList<Pair<String, FileState.State>>()
    private var filesShownMs = 0L
    private var filesDue = false

    /** Every change of a state at once, how far it is twice a second. */
    private fun noteFiles() {
        val all = files.list()
        val now = all.map { it.id to it.state }
        val wait = filesShownMs + FILES_GAP_MS - clock.nowMs()
        if (now == filesShown && wait > 0) {
            if (filesDue) return
            filesDue = true
            laterOnFiles(wait) {
                filesDue = false
                noteFiles()
            }
            return
        }
        filesShown = now
        filesShownMs = clock.nowMs()
        filesNotice.show(all)
        states.update { it.copy(files = all) }
    }

    private fun noteBlocks() = blocks.summary().let { s -> states.update { it.copy(screening = LinkState.Screening(s.rules, s.rejects, s.paused)) } }

    private fun noteScheduled() = states.update { it.copy(scheduled = scheduled.waiting) }

    private fun laterOnFiles(delayMs: Long, action: () -> Unit) {
        PhoneSync.later(filesExecutor, delayMs, action)
    }

    /** Runs on the files' thread. */
    fun onFiles(action: () -> Unit) = laterOnFiles(0, action)

    /** Android's notifications, for the mirror. */
    fun onMirror(action: (MirrorDesk) -> Unit) = hub.onDesk { action(mirror) }

    /** Something scheduled is due, or may be. */
    fun onSendTime() = hub.onDesk(scheduled::onTime)

    /** The screening role may have been given or taken. */
    fun onScreeningChanged() = hub.onDesk(blocks::onChanged)

    private var transports: Transports? = null

    private fun noteResend() = power.history.add(LinkEvent.RESEND)

    private fun laterOnHub(delayMs: Long, action: () -> Unit) {
        hubExecutor.schedule({ quietly(action) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun laterOnSync(delayMs: Long, action: () -> Unit) {
        PhoneSync.later(syncExecutor, delayMs, action)
    }

    /** Runs on the hub's thread; an exception (which may quote user data) ends only this action. */
    private fun onHub(action: Runnable) {
        try {
            hubExecutor.execute { quietly(action::run) }
        } catch (_: RejectedExecutionException) {
            // shutting down
        }
    }

    private fun quietly(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            // Nothing to do: Android reports the next change anyway.
        }
    }

    /** Starts listening; if already started, sees to what sleep held up. */
    @Synchronized
    fun start() {
        onSendTime()
        onFiles(files.incoming::sweep)
        transports?.let { return it.wake() }
        val fresh = Transports()
        try {
            fresh.open()
        } catch (e: RuntimeException) {
            fresh.close()
            states.update { it.copy(phase = LinkState.Phase.FAILED) }
            throw e
        }
        transports = fresh
        states.update { it.copy(phase = LinkState.Phase.ON, lastEnd = null) }
        MirrorService.onLinkOn()
    }

    /** Somebody has this phone in the hand. */
    fun phoneInHand() = hub.onDesk(ring::onTouched)

    /** The user takes the call that an iPhone has the sound of, on this phone. */
    fun continueHere() = hub.onCalls { calls ->
        carried?.let(calls::continueHere)
        silenceNotice.end()
    }

    fun onCheckupChanged() = hub.onDesk(checkupDesk::onChanged)

    fun onControlsChanged() = hub.onDesk(controlDesk::onChanged)

    fun onRowsChanged() = hub.onAccessChanged()

    @Synchronized
    fun stop() {
        hub.onDesk(ring::onLinkOff)
        transports?.close()
        transports = null
        secrets.close()
        states.update { it.copy(phase = LinkState.Phase.OFF) }
    }

    /** Call after a runtime permission was granted. */
    @Synchronized
    fun onPermissionsChanged() {
        transports?.wake()
        transports?.observeProviders()
        transports?.observeSims()
        transports?.callLines?.refresh()
        hub.onInboxChanged()
        hub.onCallLogChanged()
        hub.onContactsChanged()
        hub.onMmsChanged()
        hub.onAccessChanged()
        hub.onDeviceChanged()
        onScreeningChanged()
        onCheckupChanged()
    }

    fun openPairing(): PairUrl {
        val offer = secrets.open()
        return PairUrl(identity.staticKey.publicKey, identity.deviceId, offer.secret, offer.expiresAtUnixSeconds)
    }

    @Synchronized
    fun unpair(staticKey: ByteArray) {
        try {
            transports?.server?.unpair(staticKey) ?: paired.remove(staticKey)
        } finally {
            hub.onUnpaired(staticKey)
        }
    }

    /** Lives from [start] to [stop]. [close] also cleans up after a failed [open]. */
    private inner class Transports {
        val server = LinkServer(
            identity.staticKey, paired, secrets, clock,
            EventSplit(HistoryListener(hub, power.history), hubExecutor, audioBridge),
            eventExecutor = audioExecutor, awakeClock = awakeClock, keepAwake = power.awake,
        )
        private val timerExecutor = Executors.newSingleThreadScheduledExecutor { Thread(it, "simbridge-timer").apply { isDaemon = true } }
        private val timer = LinkTimer(server, timerExecutor)
        private val cleanup = ArrayDeque<() -> Unit>()
        private val observed = HashSet<String>()
        private var observesSims = false
        @Volatile private var closed = false
        private var ble: BleTransport? = null

        /** Also the wake-ups that happen without us. */
        private val battery = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                onHub(::wake)
                onCheckupChanged()
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) hub.onDeviceChanged()
            }
        }
        private val sims = SimChanges(context) {
            hub.onDeviceChanged()
            callLines.refresh()
        }
        val callLines = AndroidCallLines(context, ::onHub, calls)

        fun open() {
            val bluetooth = BleTransport(context, server, power.awake, power.history, ::onBluetooth, RecentCentrals(File(directory, "centrals")))
            bluetooth.start()
            cleanup.addFirst(bluetooth::close)
            ble = bluetooth
            openWifi()
            observeProviders()
            observeSims()
            cleanup.addFirst(callLines::close)
            callLines.refresh()
            val wakeUps = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            context.registerReceiver(battery, wakeUps) // the system only
            cleanup.addFirst { context.unregisterReceiver(battery) }
        }

        /** The phone is awake: what is overdue, because timers were not, is done now. */
        fun wake() {
            if (closed) return
            timer.wake()
            ble?.check()
            onSendTime()
        }

        /** Called on the transport's own thread, which may still be busy when the next start has begun. */
        private fun onBluetooth(state: LinkState.Bluetooth) = synchronized(cleanup) {
            if (!closed) states.update { it.copy(bluetooth = state) }
            onCheckupChanged()
        }

        private fun openWifi() {
            val tcp = try {
                TcpServer(server, LocalPeerPolicy(), UserTimeout::set)
            } catch (_: IOException) {
                return // Bluetooth alone works too
            }
            cleanup.addFirst(tcp::close)
            states.update { it.copy(wifi = true) }
            val nsd = NsdPublisher(context, identity.deviceId, tcp.port)
            cleanup.addFirst(nsd::close)
        }

        fun observeProviders() {
            observe("sms") { store.observe { hub.onInboxChanged() } }
            observe("mms") { mmsStore.observe { hub.onMmsChanged() } }
            observe("calls") { callLog.observe { hub.onCallLogChanged() } }
            observe("contacts") { contacts.observe { hub.onContactsChanged() } }
        }

        private fun observe(name: String, start: () -> () -> Unit) {
            if (name in observed) return
            try {
                cleanup.addFirst(start())
                observed += name
            } catch (_: SecurityException) {
                // Not allowed yet.
            }
        }

        fun observeSims() {
            sims.observe()
            if (observesSims) return
            observesSims = true
            cleanup.addFirst(sims::close)
        }

        fun close() {
            synchronized(cleanup) {
                closed = true
                states.update { it.copy(bluetooth = LinkState.Bluetooth.OFF, wifi = false) }
            }
            while (cleanup.isNotEmpty()) {
                try {
                    cleanup.removeFirst()()
                } catch (_: RuntimeException) {
                    // The rest must be closed too.
                }
            }
            server.stop()
            timer.close()
            timerExecutor.shutdown()
        }
    }

    private companion object {
        const val FILES_GAP_MS = 500L
    }
}
