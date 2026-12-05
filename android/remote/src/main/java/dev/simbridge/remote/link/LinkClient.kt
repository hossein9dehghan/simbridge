package dev.simbridge.remote.link

import dev.simbridge.link.store.base64Url
import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import dev.simbridge.protocol.link.KeepAwake
import dev.simbridge.protocol.link.LinkLimits
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.remote.audio.SoundWays
import dev.simbridge.remote.ble.BleConnector
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.ble.DisconnectReason
import dev.simbridge.remote.pairing.OwnKeys
import dev.simbridge.remote.pairing.PairingBook
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.pairing.ScannedCodes
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.wifi.WifiConnector
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/** What the app shows of the connection. No number, name of a person or content. */
data class RemoteState(
    val phase: Phase = Phase.STOPPED,
    /** [SimPhone.id] of the one that is used. */
    val phone: String? = null,
    /** Grows with every session; which one is active, null without one. A lost connection can be replaced so fast that nothing else shows it. */
    val activeSession: Long? = null,
    val activeKind: TransportKind? = null,
    /** The session over Wi-Fi, active or not: files stay there. */
    val wifiSession: Long? = null,
    /** Transports with a session that the phone accepted. */
    val open: Set<TransportKind> = emptySet(),
    val pairing: Boolean = false,
    val bluetooth: BlePower = BlePower.UNKNOWN,
    val wifiProblem: WifiProblem? = null,
    /** A VPN takes part. Only then can it be a reason for [wifiProblem]. */
    val hasTunnel: Boolean = false,
    val mode: ConnectionMode = ConnectionMode.AUTOMATIC,
    /** The key of the pairing cannot be read. */
    val broken: Boolean = false,
    /** The phone answers, and refuses this one: it was probably unpaired there. Pairing again with a new code helps. */
    val seemsForgotten: Boolean = false,
) {
    enum class Phase { STOPPED, UNPAIRED, SEARCHING, CONNECTING, CONNECTED }
}

/** What happened to the connection, for a history that the user can look at: kinds only. */
sealed interface LinkNote {
    data class Bluetooth(val on: Boolean) : LinkNote

    /** A Bluetooth connection to some SimBridge phone, not yet authenticated. */
    data object Connected : LinkNote
    data class Disconnected(val reason: DisconnectReason) : LinkNote

    /** This phone had been asleep for about so long. */
    data class Woken(val sleptMs: Long) : LinkNote
    data class SessionOpened(val kind: TransportKind) : LinkNote
    data class SessionClosed(val kind: TransportKind, val reason: EndReason) : LinkNote

    /** Messages go there now, because the other way is slow or good again. */
    data class MessagesMoved(val kind: TransportKind) : LinkNote

    /** The sound of a call goes there now. */
    data class SoundMoved(val kind: TransportKind) : LinkNote

    /** The phone was asked whether it is there. */
    data class Checked(val kind: TransportKind, val answered: Boolean) : LinkNote

    /** Started by the phone's advertisement, with the process gone or asleep. */
    data object WokenByPhone : LinkNote
}

/** A message from the phone. The methods may be called from any thread. */
class Incoming(
    val envelope: Envelope,
    /** Larger for a session that opened later. CallStates come on every session. */
    val session: Long,
    val kind: TransportKind,
    /** [SimPhone.id] of the phone that said it. */
    val phone: String,
    /** Not null: the phone repeats it until this was called, and ends a Bluetooth session that leaves it without an answer for 20 s. Call it once it is stored. */
    val acknowledge: (() -> Unit)? = null,
    /** An Error instead: handled, and not sent again. Does nothing where no answer is expected. */
    val refuse: (ProtoError.Code) -> Unit = {},
    /** Not null for a request of the phone (FilePull): the answer goes back on its session. */
    val reply: ((Envelope.Builder) -> Unit)? = null,
)

/** An open, authenticated sound connection; the messages on it are those of `audio.md`. The methods may be called from any thread. */
interface AudioConnection {
    /** TCP or L2CAP. */
    val kind: TransportKind
    val isOpen: Boolean

    /** Sealed and queued here, and what the system has not delivered, as far as it says. */
    val waitingBytes: Int

    /** False: too much waits already, or it is over. */
    fun send(message: ByteArray): Boolean
    fun close()
}

/** On the loop: hand the work over. */
interface AudioListener {
    fun onMessage(connection: AudioConnection, message: ByteArray) {}
    fun onClosed(connection: AudioConnection) {}

    /** The transport took something, and is ready for more. */
    fun onWritten(connection: AudioConnection) {}
}

/**
 * The connection to the SIM phone that is used: connects, authenticates and reconnects by itself, on both ways; the newest session of a kind counts, Wi-Fi is the
 * active one and Bluetooth the standby. Everything is called on the loop; [dev.simbridge.remote.RemoteLink] is for everybody else.
 *
 * Outgoing messages are delivered at most once. When a session ends, its requests fail with CONNECTION_LOST and nothing is sent again by itself.
 */
class LinkClient(
    private val loop: Loop,
    private val ble: BleConnector,
    private val wifi: WifiConnector,
    private val book: PairingBook,
    private val keys: OwnKeys,
    private val keepAwake: KeepAwake = KeepAwake.NONE,
    private val limits: LinkLimits = LinkLimits(),
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    /** How long the CPU slept since it was started. */
    private val sleptMs: () -> Long = { 0 },
    private val random: () -> Double = Math::random,
) : SoundWays {
    interface Listener {
        fun onState(state: RemoteState) {}
        fun onMessage(message: Incoming) {}
        fun onNote(note: LinkNote) {}

        /** Forgotten: by the user, or by the phone. Its data here is nobody's any more. */
        fun onForgotten(phone: SimPhone, byPhone: Boolean) {}
    }

    private class Attempt(val id: Long) {
        var giveUp: () -> Unit = {}
        var runner: SessionRunner? = null
        var hold: KeepAwake.Hold? = null
    }

    private class Control(val runner: SessionRunner, val number: Long) {
        /** The phone sent a record, so it verified ClientFinished. Until then it may still refuse us. */
        var confirmed = false
    }

    private class Target(val runner: SessionRunner, val requestId: Long)

    private class Pairing(val before: SimPhone?, var secret: ByteArray?, val expiresAtS: Long, val done: (PairingProblem?) -> Unit) {
        var timer: Loop.Timer? = null
    }

    private var listener: Listener = object : Listener {}
    private var started = false
    private var phone: SimPhone? = null
    private var key: StaticKeyAgreement? = null
    private var broken = false
    private var pairing: Pairing? = null
    private val selector = TransportSelector()
    private val attempts = HashMap<TransportKind, Attempt>()
    private val sessions = HashMap<TransportKind, Control>()
    private val audio = LinkedHashSet<Audio>()
    private var repeats = RepeatFilter<Target>()
    private val diagnosis = WifiDiagnosis()
    private val watch = WifiWatch()
    private var pinging = false
    private var pathSeen = NetworkPath(false)

    /** Where the phone was told last to send messages. */
    private var told: TransportKind? = null
    private var ids = 0L
    private var foreground = false
    private var callActive = false
    private var wifiRuns = false
    private var bluetooth = BlePower.UNKNOWN
    private var lastSlept = sleptMs()

    /** Handshakes in a row that a phone that must be ours ended without a word. */
    private var refusals = 0
    private val wake = Deadline(loop) { refresh() }
    private val linger = Deadline(loop) { refresh() }

    var state = RemoteState()
        private set

    // ------------------------------------------------------------ life

    /** Once, before everything else. */
    fun begin(listener: Listener) {
        this.listener = listener
        ble.onPower = { power ->
            bluetooth = power
            selector.bleAvailable = power == BlePower.ON
            refresh()
        }
        wifi.onMatches = { available, isNew ->
            selector.setTcpAvailable(available, isNew)
            diagnosis.found(available, isNew, loop.nowMs())
            refresh()
        }
        wifi.onConnect = { failure ->
            if (failure == null) diagnosis.connected() else diagnosis.failed(failure)
            refresh()
        }
        wifi.onPath = ::pathChanged
        ble.begin()
        wifi.begin()
        look()
    }

    /** Loads the pairing and keeps connecting until [stop]. */
    fun start() {
        if (started) return
        started = true
        load()
        if (phone != null && key != null) beginConnecting()
        refresh()
    }

    fun stop() {
        cancelPairing()
        if (!started) return
        started = false
        endConnecting(null)
        phone = null
        key = null
        refresh()
    }

    private fun load() {
        phone = book.current
        broken = false
        key = phone?.let {
            try {
                keys.load(it.keyId).also { found -> broken = found == null }
            } catch (_: Exception) {
                broken = true // perhaps only now: the next start tries again
                null
            }
        }
    }

    /** The app is looked at. */
    fun setForeground(on: Boolean) {
        if (on == foreground) return
        foreground = on
        selector.foreground = on
        if (on) {
            selector.retryNow()
            selector.preferred = null
        }
        ble.setForeground(on)
        refresh()
        if (on) verify()
    }

    /** A call is there: Wi-Fi is kept beside Bluetooth. An open [AudioConnection] counts as one by itself. */
    fun setCallActive(on: Boolean) {
        callActive = on
        callsChanged()
    }

    private fun callsChanged() {
        selector.callActive = callActive || audio.isNotEmpty()
        refresh()
    }

    /** What the user does not allow is closed at once. */
    fun setMode(mode: ConnectionMode) {
        if (mode == selector.mode) return
        selector.mode = mode
        selector.retryNow()
        refresh()
    }

    /** The user wants it now. */
    fun retryNow() {
        selector.retryNow()
        ble.clearPenalties()
        ble.refreshPower()
        if (started && broken) {
            load()
            if (key != null) beginConnecting()
        }
        refresh()
        ble.wake()
        verify()
    }

    /** A permission may have come or gone. */
    fun permissionsChanged() {
        ble.refreshPower()
        refresh()
    }

    /** The phone's advertisement was seen. */
    fun wokenByPhone() {
        listener.onNote(LinkNote.WokenByPhone)
        ble.wake()
    }

    /** Asks the phone on every open session whether it is there, and replaces those without an answer. */
    fun verify() {
        check(TransportKind.GATT, WAKE_MS)
        check(TransportKind.TCP, PATIENT_MS)
    }

    private fun check(kind: TransportKind, withinMs: Long) = ask(kind, withinMs) {}

    override fun ask(kind: TransportKind, withinMs: Long, done: (Boolean) -> Unit) {
        val session = sessions[kind]?.takeIf { it.confirmed } ?: return done(false)
        session.runner.roundTrip(withinMs) { answered ->
            if (sessions[kind] !== session) return@roundTrip done(false)
            listener.onNote(LinkNote.Checked(kind, answered != null))
            if (answered == null) {
                session.runner.close(EndReason.UNRESPONSIVE)
                closeAudio(kind)
            }
            done(answered != null)
        }
    }

    /** Time passes only while this phone is awake, so a look that comes late says that it slept. */
    private fun look() {
        loop.later(LOOK_MS) {
            val slept = sleptMs()
            if (slept - lastSlept >= SLEEP_MS) {
                listener.onNote(LinkNote.Woken(slept - lastSlept))
                verify()
            }
            lastSlept = slept
            watchWifi()
            look()
        }
    }

    private fun pathChanged(path: NetworkPath) {
        if (path == pathSeen) return
        pathSeen = path
        diagnosis.changed(path, loop.nowMs())
        watch.reset()
        selector.retryNow(TransportKind.TCP)
        refresh()
        // Another Wi-Fi, or none: the old connection may be dead without a word.
        check(TransportKind.TCP, PATIENT_MS)
    }

    /** Outside calls, with the app looked at: a Wi-Fi that is slow or says nothing is left to itself until it is good again. */
    private fun watchWifi() {
        val runner = sessions[TransportKind.TCP]?.runner
        if (!foreground || callActive || audio.isNotEmpty() || runner == null || selector.confirmed.size < 2 || !runner.knows(PhoneFeatures.USE)) return watch.reset()
        if (!pinging) {
            pinging = true
            runner.roundTrip(PING_MS) { ms ->
                pinging = false
                if (sessions[TransportKind.TCP]?.runner === runner) watch.pinged(ms)
            }
        }
        // Of the last Ping: this one is on its way.
        when (watch.look()) {
            true -> prefer(TransportKind.GATT)
            false -> prefer(null)
            null -> Unit
        }
    }

    /** Where messages go from now on, instead of where the rule of transport.md sends them. */
    override fun prefer(kind: TransportKind?) {
        if (selector.preferred == kind) return
        selector.preferred = kind
        selector.active?.let { listener.onNote(LinkNote.MessagesMoved(it)) }
        refresh()
    }

    // ------------------------------------------------------------ pairing

    val phones: List<SimPhone> get() = book.list()

    /** Another one of the paired phones. */
    fun use(id: String) {
        if (pairing != null || book.get(id) == null || id == phone?.id) return
        try {
            book.use(id)
        } catch (_: IOException) {
            return
        }
        switchTo()
    }

    /** What the phone calls itself. */
    fun rename(id: String, name: String) {
        val known = book.get(id) ?: return
        if (known.name == name) return
        save(known.with(name = name))
    }

    private fun save(new: SimPhone) {
        if (phone?.id == new.id) phone = new
        if (!new.confirmed) return
        try {
            book.put(new, use = false)
        } catch (_: IOException) {
            // Only a hint or a name.
        }
        publish()
    }

    private fun switchTo() {
        endConnecting(null)
        repeats = RepeatFilter()
        refusals = 0
        load()
        if (started && key != null) beginConnecting()
        refresh()
    }

    /** Pairs with the phone that shows [code]. [done] is called once: null when the phone showed that it knows us. The phone that was used until now stays paired. */
    fun pair(code: String, timeoutMs: Long = PAIRING_MS, done: (PairingProblem?) -> Unit) {
        if (!started || pairing != null) return done(PairingProblem.BUSY)
        val url = PairUrl.parse(code) ?: return done(if (ScannedCodes.isNewer(code)) PairingProblem.NEWER_APP else PairingProblem.NOT_A_CODE)
        val keyId = base64Url(ByteArray(9).also(SecureRandom()::nextBytes))
        val fresh = try {
            keys.create(keyId)
        } catch (_: Exception) {
            return done(PairingProblem.THIS_PHONE)
        }
        val before = phone
        endConnecting(null)
        repeats = RepeatFilter()
        phone = SimPhone(url.responderStatic, url.deviceId, keyId, confirmed = false, wallClockMs())
        key = fresh
        broken = false
        val mine = Pairing(before, url.pairingSecret, url.expiresAtUnixSeconds, done)
        pairing = mine
        mine.timer = loop.later(timeoutMs) { if (pairing === mine) failPairing(null) }
        ble.clearPenalties()
        beginConnecting()
        refresh()
    }

    fun cancelPairing() = failPairing(PairingProblem.CANCELLED)

    private fun failPairing(problem: PairingProblem?) {
        val mine = pairing ?: return
        pairing = null
        mine.timer?.cancel()
        val power = bluetooth
        endConnecting(null)
        phone?.keyId?.let(::deleteKey)
        load()
        if (started && key != null) beginConnecting()
        refresh()
        mine.done(
            problem ?: when {
                // Only the phone decides whether a code is too old, and it does not say why it refuses. This clock may be wrong: it explains a failure and prevents nothing.
                mine.expiresAtS * 1000 <= wallClockMs() -> PairingProblem.EXPIRED
                // Wi-Fi alone can be enough, so Bluetooth is only blamed when nothing answered.
                power == BlePower.OFF -> PairingProblem.BLUETOOTH_OFF
                power == BlePower.NO_PERMISSION || power == BlePower.NO_LOCATION -> PairingProblem.BLUETOOTH_NOT_ALLOWED
                else -> PairingProblem.NO_ANSWER
            },
        )
    }

    private fun confirmPairing() {
        val mine = pairing ?: return
        val new = phone?.with(confirmed = true) ?: return
        // Paired again with a phone that was known: its old key is of no use.
        val old = book.get(new.id)
        try {
            book.put(new, use = true)
        } catch (_: IOException) {
            return failPairing(PairingProblem.THIS_PHONE)
        }
        if (old != null && old.keyId != new.keyId) deleteKey(old.keyId)
        phone = new
        pairing = null
        mine.timer?.cancel()
        refresh()
        mine.done(null)
    }

    private fun deleteKey(keyId: String) {
        try {
            keys.delete(keyId)
        } catch (_: Exception) {
            // Without its record it opens nothing.
        }
    }

    /** Forgets a phone and its key here, and tells it if it is connected. [done]: it was told, or there was nobody to tell. */
    fun unpair(id: String, done: () -> Unit = {}) {
        if (pairing != null) cancelPairing()
        val gone = book.get(id) ?: return done()
        val isCurrent = gone.id == phone?.id
        forget(gone)
        if (isCurrent) endConnecting(active)
        listener.onForgotten(gone, byPhone = false)
        if (isCurrent) {
            // The next one is looked for when this one has been told: they might be the same device.
            phone = null
            key = null
            loop.later(LEAVE_MS) {
                if (pairing == null && phone == null) switchTo()
                done()
            }
            refresh()
        } else {
            publish()
            done()
        }
    }

    private fun forget(gone: SimPhone) {
        try {
            book.remove(gone.id)
        } catch (_: IOException) {
            // Without its key the rest opens nothing.
        }
        deleteKey(gone.keyId)
    }

    private fun unpairedByPhone() {
        val gone = phone ?: return
        if (pairing != null) return failPairing(null)
        forget(gone)
        listener.onForgotten(gone, byPhone = true)
        switchTo()
    }

    // ------------------------------------------------------------ messages

    /** The session for everything that is not a reply. */
    private val active: SessionRunner? get() = selector.active?.let { sessions[it]?.runner }

    private fun remote(result: Result<Envelope>): Result<Envelope> {
        val reply = result.getOrNull()
        return if (reply != null && reply.hasError()) Result.failure(LinkFailure(LinkFailure.Kind.REMOTE, reply.error.code)) else result
    }

    /**
     * [done] is called once, on the loop: with the reply, or with a [LinkFailure]. [session]: only while that one is the active one, for what has meaning on one
     * session; [onOpen]: on that one, active or not, for files. Returns what takes the request back; [done] is not called then.
     */
    fun request(envelope: Envelope.Builder, timeoutMs: Long, session: Long? = null, onOpen: Boolean = false, done: (Result<Envelope>) -> Unit): () -> Unit {
        val control = if (onOpen) sessions.values.firstOrNull { it.number == session && it.confirmed } else selector.active?.let(sessions::get)
        if (control == null || (session != null && control.number != session)) {
            done(Result.failure(LinkFailure(if (session == null) LinkFailure.Kind.NOT_CONNECTED else LinkFailure.Kind.CONNECTION_LOST)))
            return {}
        }
        val id = control.runner.request(envelope, timeoutMs) { done(remote(it)) } ?: return {}
        return { control.runner.cancelRequest(id) }
    }

    /** Without waiting for an answer. False: there is no session, or it could not be sent. */
    fun send(envelope: Envelope.Builder): Boolean = active?.trySend(envelope) != null

    /** Moves much for a while: Bluetooth with short intervals. */
    override fun hurry(on: Boolean) {
        sessions[TransportKind.GATT]?.runner?.transport?.hurry(on)
    }

    private fun deliver(envelope: Envelope, runner: SessionRunner, session: Long) {
        if (envelope.hasUnpair()) return unpairedByPhone()
        val target = Target(runner, envelope.requestId)
        val kind = runner.transport.kind
        val from = phone?.id ?: return
        val refuse = { code: ProtoError.Code -> loop.post { answer(target, Envelope.newBuilder().setError(ProtoError.newBuilder().setCode(code))) } }
        if (envelope.inReplyTo != 0L) return listener.onMessage(Incoming(envelope, session, kind, from))
        when (envelope.payloadCase) {
            // Storing one again changes nothing, so repeats need no memory here.
            Envelope.PayloadCase.CALL_LOG_PAGE, Envelope.PayloadCase.CONTACTS_PAGE, Envelope.PayloadCase.MMS_PAGE ->
                listener.onMessage(Incoming(envelope, session, kind, from, { loop.post { ack(target) } }, refuse))
            Envelope.PayloadCase.FILE_PULL -> listener.onMessage(Incoming(envelope, session, kind, from, null, refuse) { reply -> loop.post { answer(target, reply) } })
            in PUSHES -> when (val verdict = repeats.receive(envelope, target)) {
                RepeatFilter.Verdict.Ordinary -> listener.onMessage(Incoming(envelope, session, kind, from))
                is RepeatFilter.Verdict.New -> listener.onMessage(Incoming(envelope, session, kind, from, { loop.post { repeats.acknowledge(verdict.key).forEach(::ack) } }, refuse))
                RepeatFilter.Verdict.Waiting -> Unit
                // The Ack got lost with its session.
                RepeatFilter.Verdict.Stored -> ack(target)
            }
            // Something that only the other side answers, or that a later version sends. Never left without an answer.
            else -> answer(target, Envelope.newBuilder().setError(ProtoError.newBuilder().setCode(ProtoError.Code.UNSUPPORTED)))
        }
    }

    private fun ack(target: Target) = answer(target, Envelope.newBuilder().setAck(Ack.getDefaultInstance()))

    /** A reply goes on the session that its request came on. If that is gone, the phone sends the message again. */
    private fun answer(target: Target, envelope: Envelope.Builder) {
        target.runner.trySend(envelope.setInReplyTo(target.requestId))
    }

    // ------------------------------------------------------------ sound

    override val ways: Set<TransportKind> get() = selector.confirmed.toSet()
    override val activeWay: TransportKind? get() = selector.active
    override val mayMove: Boolean get() = selector.mode == ConnectionMode.AUTOMATIC
    override fun knows(feature: Int): Boolean = sessions.values.any { it.confirmed && it.runner.knows(feature) }

    override fun ping(kind: TransportKind, done: (Long?) -> Unit) {
        val runner = sessions[kind]?.runner ?: return done(null)
        runner.roundTrip(PING_MS, done = done)
    }

    override fun signal(done: (Int?) -> Unit) = sessions[TransportKind.GATT]?.runner?.transport?.signal(done) ?: done(null)
    override fun soundMoved(kind: TransportKind) = listener.onNote(LinkNote.SoundMoved(kind))

    /** One more sound connection, on the transport of the open session of [kind] (GATT: over L2CAP). [done] gets null if it did not work. */
    override fun openAudio(kind: TransportKind, listener: AudioListener, done: (AudioConnection?) -> Unit) {
        val control = sessions[kind]?.takeIf { it.confirmed } ?: return done(null)
        val phone = phone
        val key = key
        if (phone == null || key == null || pairing != null) return done(null)
        control.runner.transport.openAudio { transport ->
            if (transport == null || sessions.isEmpty()) {
                transport?.close()
                return@openAudio done(null)
            }
            Audio(transport, Credentials(key, phone.responderStatic), listener, done).start()
        }
    }

    private inner class Audio(transport: RemoteTransport, credentials: Credentials, private val taker: AudioListener, done: (AudioConnection?) -> Unit) : AudioConnection, SessionRunner.Listener {
        private var told: ((AudioConnection?) -> Unit)? = done
        private val runner = SessionRunner(loop, Channel.AUDIO, transport, credentials, limits, this)
        override val kind = transport.kind

        @Volatile
        override var isOpen = false
            private set

        /** Handed over here, and not sealed yet. */
        private val handed = AtomicInteger()
        override val waitingBytes: Int get() = handed.get() + runner.unsentBytes + runner.transport.unacknowledgedBytes

        fun start() {
            audio += this
            callsChanged()
            runner.start()
        }

        override fun send(message: ByteArray): Boolean {
            if (!isOpen || waitingBytes > MAX_AUDIO_WAITING) return false
            handed.addAndGet(message.size)
            loop.post {
                runner.sendAudio(message)
                handed.addAndGet(-message.size)
            }
            return true
        }

        override fun close() = loop.post { end(EndReason.LOCAL) }

        fun end(reason: EndReason) {
            runner.close(reason)
        }

        override fun onEstablished(runner: SessionRunner) {
            isOpen = true
            told?.invoke(this)
            told = null
        }

        override fun onAudio(runner: SessionRunner, frame: ByteArray) = taker.onMessage(this, frame)

        override fun onWritten(runner: SessionRunner) = taker.onWritten(this)

        override fun onClosed(runner: SessionRunner, reason: EndReason) {
            val was = isOpen
            isOpen = false
            audio -= this
            told?.invoke(null)
            told = null
            if (was) taker.onClosed(this)
            callsChanged()
        }
    }

    /** Null: all of them. */
    private fun closeAudio(kind: TransportKind?) {
        val over = if (kind == TransportKind.GATT) TransportKind.L2CAP else kind
        audio.filter { over == null || it.kind == over }.forEach { it.end(EndReason.CLOSED) }
    }

    // ------------------------------------------------------------ connecting

    private fun beginConnecting() {
        selector.foreground = foreground
        ble.setHint(phone?.hint)
        selector.setEnabled(true)
    }

    private fun endConnecting(informed: SessionRunner?) {
        selector.setEnabled(false)
        attempts.keys.toList().forEach(::cancelAttempt)
        val open = sessions.values.toList()
        sessions.clear()
        closeAudio(null)
        open.forEach { if (it.runner === informed) it.runner.leave() else it.runner.close() }
        stopWifi()
        // What says goodbye keeps its connection; the next one is looked for only afterwards.
        if (informed == null || informed.transport.kind != TransportKind.GATT) ble.setWanted(false)
        told = null
        watch.reset()
    }

    private fun stopWifi() {
        if (!wifiRuns) return
        wifiRuns = false
        diagnosis.searching(false, loop.nowMs())
        wifi.stop()
    }

    /** Starts and ends attempts as the selector wants, and tells the state. */
    private fun refresh() {
        val now = loop.nowMs()
        val phone = phone
        if (selector.enabled && selector.wantsWifi && phone != null && pathSeen.onWifi) {
            if (!wifiRuns) {
                wifiRuns = true
                diagnosis.searching(true, now)
                wifi.start(phone.deviceId)
            }
        } else {
            stopWifi()
        }
        val plan = selector.plan(now)
        var wanted = plan.attempts
        if (pairing != null) {
            // The secret works once, and a second handshake with it would count as a failed pairing.
            val busy = WAYS.firstOrNull { attempts[it]?.runner != null || sessions[it] != null }
            if (busy != null) wanted = wanted intersect setOf(busy)
        }
        for (kind in plan.close) {
            if (selector.mode.allows(kind) && sessions[kind]?.runner?.isWaiting == true) {
                // Only a Wi-Fi that Bluetooth makes needless: what was asked there is answered there, and new things go the other way.
                selector.preferred = TransportKind.GATT
                linger.set(now + LINGER_MS)
                continue
            }
            val session = sessions.remove(kind) ?: continue
            if (session.confirmed) listener.onNote(LinkNote.SessionClosed(kind, EndReason.LOCAL))
            selector.closedLocally(kind)
            closeAudio(kind)
            session.runner.close()
        }
        if (sessions.isEmpty() && audio.isNotEmpty()) closeAudio(null)
        for (kind in WAYS) if (kind in attempts && kind !in wanted) cancelAttempt(kind)
        for (kind in WAYS) if (kind !in attempts && kind in wanted) launch(kind)
        ble.setWanted(
            selector.enabled && selector.wantsBluetooth &&
                (TransportKind.GATT in sessions || attempts[TransportKind.GATT]?.runner != null || TransportKind.GATT in plan.attempts || !isPairingOverWifi),
        )
        tellActive()
        val notice = if (TransportKind.TCP in sessions) null else diagnosis.wakeAt(now)
        wake.set(listOfNotNull(plan.wakeAtMs, notice).minOrNull())
        publish()
    }

    private val isPairingOverWifi get() = pairing != null && (attempts[TransportKind.TCP]?.runner != null || TransportKind.TCP in sessions)

    /** The phone follows the rule of transport.md, or the last Ping with `use`. Where that differs from here, it is told. */
    private fun tellActive() {
        told?.let { if (sessions[it]?.confirmed != true) told = null }
        val active = selector.active ?: return
        val runner = sessions[active]?.runner ?: return
        val theirs = told ?: if (TransportKind.TCP in selector.confirmed) TransportKind.TCP else TransportKind.GATT
        if (active == theirs) return
        told = active
        if (runner.knows(PhoneFeatures.USE)) runner.roundTrip(PING_MS, use = true) {}
    }

    private fun launch(kind: TransportKind) {
        val attempt = Attempt(++ids)
        attempts[kind] = attempt
        if (kind == TransportKind.TCP) {
            attempt.giveUp = wifi.connect { transport -> if (transport == null) attemptFailed(kind, attempt, candidateFailed = false) else connected(kind, attempt, transport) }
        } else {
            attempt.giveUp = ble::cancel
            ble.connect { transport -> connected(kind, attempt, transport) }
        }
    }

    private fun cancelAttempt(kind: TransportKind) {
        val attempt = attempts.remove(kind) ?: return
        attempt.hold?.close()
        val runner = attempt.runner
        if (runner != null) runner.close() else attempt.giveUp()
    }

    private fun connected(kind: TransportKind, attempt: Attempt, transport: RemoteTransport) {
        val phone = phone
        val key = key
        if (attempts[kind] !== attempt || phone == null || key == null) return transport.close()
        val runner = SessionRunner(loop, Channel.CONTROL, transport, Credentials(key, phone.responderStatic, pairing?.secret), limits, ControlListener(kind, attempt))
        attempt.runner = runner
        // A handshake that is left half done by sleep would stay so: no event would ever come again.
        attempt.hold = keepAwake.begin()
        refresh()
        if (attempts[kind] === attempt) runner.start()
    }

    private fun attemptFailed(kind: TransportKind, attempt: Attempt, candidateFailed: Boolean) {
        if (attempts[kind] !== attempt) return
        attempts.remove(kind)
        attempt.hold?.close()
        // Over Bluetooth any SimBridge phone nearby is a candidate. A stranger says nothing about ours, so the next one is tried at once; the connector makes each failed one wait.
        if (kind == TransportKind.TCP || !candidateFailed) selector.failed(kind, loop.nowMs(), random())
        refresh()
    }

    private inner class ControlListener(private val kind: TransportKind, private val attempt: Attempt) : SessionRunner.Listener {
        private fun isOpen(runner: SessionRunner) = sessions[kind]?.runner === runner

        override fun onEstablished(runner: SessionRunner) {
            if (attempts[kind] !== attempt) return
            attempts.remove(kind)
            sessions[kind] = Control(runner, ++ids)
            selector.established(kind, loop.nowMs())
            // The phone burns it once it verified ClientFinished, which is on its way now.
            pairing?.secret = null
            refresh()
        }

        override fun onConfirmed(runner: SessionRunner) {
            attempt.hold?.close()
            if (!isOpen(runner)) return
            refusals = 0
            listener.onNote(LinkNote.SessionOpened(kind))
            sessions.getValue(kind).confirmed = true
            selector.confirmed(kind)
            val candidate = runner.transport.candidate
            if (kind == TransportKind.TCP) wifi.forgive(candidate) else ble.forgive(candidate)
            runner.transport.authenticated()
            if (kind == TransportKind.GATT) phone?.let { if (it.hint != candidate) save(it.with(hint = candidate)) }
            confirmPairing()
            refresh()
        }

        override fun onReceived(runner: SessionRunner, envelope: Envelope) {
            if (isOpen(runner)) deliver(envelope, runner, sessions.getValue(kind).number)
        }

        override fun onClosed(runner: SessionRunner, reason: EndReason) {
            attempt.hold?.close()
            val control = sessions[kind]
            if (control?.runner === runner) {
                sessions.remove(kind)
                if (control.confirmed) listener.onNote(LinkNote.SessionClosed(kind, reason))
                selector.closed(kind, loop.nowMs(), random())
                // The sound of a TCP session does not outlive its network; over the air it ends with the link.
                if (sessions.isEmpty()) closeAudio(null)
                refresh()
            } else {
                // Before the next attempt starts, so that it tries another one. Over Bluetooth the connector knows it first.
                if (kind == TransportKind.TCP && reason != EndReason.LOCAL) wifi.penalize(runner.transport.candidate)
                // Found by its tag, or under the address of last time.
                val ours = kind == TransportKind.TCP || runner.transport.candidate == phone?.hint
                if (ours && pairing == null && (reason == EndReason.CLOSED || reason == EndReason.RESET)) refusals++
                attemptFailed(kind, attempt, candidateFailed = true)
            }
        }
    }

    // ------------------------------------------------------------

    private fun publish() {
        val active = selector.active
        val phase = when {
            !started -> RemoteState.Phase.STOPPED
            phone == null -> RemoteState.Phase.UNPAIRED
            active != null -> RemoteState.Phase.CONNECTED
            attempts.values.any { it.runner != null } || sessions.isNotEmpty() -> RemoteState.Phase.CONNECTING
            else -> RemoteState.Phase.SEARCHING
        }
        val new = RemoteState(
            phase, phone?.takeIf { it.confirmed }?.id, active?.let { sessions[it]?.number }, active, sessions[TransportKind.TCP]?.takeIf { it.confirmed }?.number,
            sessions.filterValues { it.confirmed }.keys.toSet(), pairing != null, bluetooth, diagnosis.problem(sessions[TransportKind.TCP]?.confirmed == true, loop.nowMs()),
            diagnosis.hasTunnel, selector.mode, broken, refusals >= REFUSALS,
        )
        if (new == state) return
        state = new
        listener.onState(new)
    }

    companion object {
        /** transport.md: coming to the foreground, or waking up, on Bluetooth. */
        const val WAKE_MS = 5_000L

        /** After the network came back, with no hurry: Wi-Fi may be waking up. */
        const val PATIENT_MS = 3_000L
        const val PING_MS = 1_500L
        const val LOOK_MS = 5_000L

        /** A sleep that matters for a connection. */
        const val SLEEP_MS = 30_000L
        const val PAIRING_MS = 60_000L
        private const val LEAVE_MS = 2_500L
        private const val REFUSALS = 3

        /** Between two looks whether a needless connection has answered everything. */
        private const val LINGER_MS = 500L
        private const val MAX_AUDIO_WAITING = 64 * 1024

        /** What R says by itself; everything else is refused. */
        private val PUSHES = setOf(
            Envelope.PayloadCase.SMS_RECEIVED, Envelope.PayloadCase.SMS_STATUS, Envelope.PayloadCase.CALL_STATE, Envelope.PayloadCase.CALL_SNAPSHOT,
            Envelope.PayloadCase.SIM_LIST, Envelope.PayloadCase.DEVICE_STATUS, Envelope.PayloadCase.AUDIO_CHANNEL_INFO, Envelope.PayloadCase.ERROR, Envelope.PayloadCase.ACK,
            // States of what this phone asked for; they need no answer.
            Envelope.PayloadCase.SHARING_STATE, Envelope.PayloadCase.RING_STATE, Envelope.PayloadCase.USSD_STATE, Envelope.PayloadCase.CHECKUP_REPORT,
            Envelope.PayloadCase.CONTROL_STATE, Envelope.PayloadCase.FILE_OFFER, Envelope.PayloadCase.FILE_STATE, Envelope.PayloadCase.SCHEDULED_LIST,
            Envelope.PayloadCase.BLOCK_STATE, Envelope.PayloadCase.MIRROR_CHANGE, Envelope.PayloadCase.PHONE_ACCESS, Envelope.PayloadCase.ROWS_STATE,
            // What the other devices did (several.md).
            Envelope.PayloadCase.ELSEWHERE,
        )
    }
}
