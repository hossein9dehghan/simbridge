package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.PairingState
import dev.simbridge.protocol.crypto.Records
import dev.simbridge.protocol.crypto.Responder
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Ping
import dev.simbridge.protocol.v1.Pong
import dev.simbridge.protocol.v1.Unpair
import dev.simbridge.protocol.v1.Error as ProtoError
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The responder (Android) side of `transport.md`, independent of any transport: handshakes, limits, timeouts,
 * session replacement, the audio rule, Ping, Unpair and Envelope dispatch. Has no threads of its own: transports push
 * messages in, and something must call [poll] after [nextDelayMs] (see [LinkTimer]).
 *
 * [clock] runs while the CPU sleeps. Only what must not be stretched by sleep is measured with it: the handshake limit (an
 * unauthenticated connection must not keep its slot for hours, nor a pairing attempt live on), the pairing secret's
 * expiry (in [PairingSecrets]) and the moment a connection stays open for our Unpair. [awakeClock] stands still then.
 * Everything about sessions is measured with it, because a sleeping phone neither sends nor hears: TCP's Ping and silence
 * limits, and GATT's Ack limit. GATT sessions have no silence limit and no Ping.
 */
class LinkServer(
    private val staticKey: StaticKeyAgreement,
    private val paired: PairedKeys,
    private val secrets: PairingSecrets,
    private val clock: LinkClock,
    private val listener: LinkListener,
    internal val limits: LinkLimits = LinkLimits(),
    eventExecutor: Executor = Executor(Runnable::run),
    private val awakeClock: LinkClock = clock,
    internal val keepAwake: KeepAwake = KeepAwake.NONE,
) {
    /**
     * Guards every connection's phase and the collections below. Only the pairing stores are called with it
     * held (so that unpairing cannot race with a handshake); never the listener, a transport, or crypto.
     */
    internal val lock = Any()
    private val pending = LinkedHashSet<LinkConnection>()
    private val controls = HashMap<ControlSlot, LinkConnection>()
    private val active = HashMap<String, LinkConnection>()
    /** By the kind of the connection: one on each way (`audio.md`, "Two ways"). */
    private val audios = HashMap<ControlSlot, LinkConnection>()

    /** The kind that an initiator asked for with Ping.use, while its session there is open. */
    private val preferred = HashMap<String, TransportKind>()

    /** Closed for everything but the transport, which may still have to deliver our Unpair; and when that ends. */
    private val leaving = LinkedHashMap<LinkTransport, Long>()
    private val events = SerialEvents(eventExecutor)
    private var stopped = false

    /** How much longer [clock] than [awakeClock] had run when [poll] last looked. */
    private var sleptMs = clock.nowMs() - awakeClock.nowMs()

    /** Called (without locks) whenever a deadline earlier than previously announced may exist. */
    @Volatile
    var onDeadlineAdded: () -> Unit = {}

    /**
     * Registers a new connection. Returns null, after closing [transport], when too many unauthenticated
     * connections are open or the server was stopped.
     */
    fun connect(kind: TransportKind, transport: LinkTransport): LinkConnection? {
        closeLate() // the timer may have been asleep, and a dead connection must not keep this one out
        val connection = synchronized(lock) {
            if (stopped || pending.size >= limits.maxUnauthenticated) null
            else LinkConnection(this, kind, transport, clock.nowMs()).also(pending::add)
        }
        if (connection == null) transport.close() else onDeadlineAdded()
        return connection
    }

    /** How long until [poll] must run next, or null if nothing is waiting. */
    fun nextDelayMs(): Long? = synchronized(lock) {
        val now = clock.nowMs()
        val awakeNow = awakeClock.nowMs()
        listOfNotNull(
            pending.minOfOrNull { it.handshakeDeadlineMs - now },
            leaving.values.minOfOrNull { it - now },
            controls.values.mapNotNull { if (it.kind == TransportKind.GATT) it.ackDeadlineMs else minOf(it.idleDeadlineMs, it.pingDueMs) }
                .minOfOrNull { it - awakeNow },
        ).minOrNull()?.coerceAtLeast(0)
    }

    /** Closes connections whose handshake, idle or Ack time is over, and sends the Pings that are due. */
    fun poll() {
        closeLate()
        val now = clock.nowMs()
        val awakeNow = awakeClock.nowMs()
        val idle: List<LinkConnection>
        val unanswered: List<LinkConnection>
        val quiet: List<LinkConnection>
        val left: List<LinkTransport>
        synchronized(lock) {
            val (gatt, tcp) = controls.values.partition { it.kind == TransportKind.GATT }
            val slept = now - awakeNow
            // After a sleep the peer gets a Ping and a fresh limit: it may have talked to us all the time.
            if (slept - sleptMs >= limits.pingIntervalMs) tcp.forEach { it.afterSleep(awakeNow) }
            sleptMs = slept
            idle = tcp.filter { awakeNow >= it.idleDeadlineMs }
            quiet = tcp.filter { awakeNow >= it.pingDueMs && awakeNow < it.idleDeadlineMs }
            unanswered = gatt.filter { c -> c.ackDeadlineMs.let { it != null && awakeNow >= it } }
            left = leaving.filterValues { now >= it }.keys.toList()
            leaving.keys.removeAll(left.toSet())
        }
        idle.forEach { it.close(CloseReason.IDLE_TIMEOUT) }
        unanswered.forEach { it.close(CloseReason.NO_ACK) }
        quiet.forEach { it.ping(awakeNow) }
        left.forEach { it.close() }
    }

    private fun closeLate() {
        val now = clock.nowMs()
        synchronized(lock) { pending.filter { now >= it.handshakeDeadlineMs } }.forEach { it.close(CloseReason.HANDSHAKE_TIMEOUT) }
    }

    /**
     * Forgets an initiator, tells it on the active session if there is one, and drops all of its connections, including
     * handshakes about to finish. Nothing it sends counts any more, even while the Unpair is on its way.
     */
    fun unpair(initiatorStatic: ByteArray) {
        val key = keyId(initiatorStatic)
        var open = emptyList<LinkConnection>()
        var informed: LinkConnection? = null
        try {
            synchronized(lock) {
                open = connectionsOf(key)
                informed = active[key]
                paired.remove(initiatorStatic.copyOf())
            }
        } finally {
            // Even if the store could not be written (the caller learns by the exception), the link ends now.
            val messenger = informed?.takeIf { it.sendUnpair() }
            if (messenger != null && messenger.leave(CloseReason.UNPAIRED)) onDeadlineAdded()
            open.forEach { if (it !== messenger) it.close(CloseReason.UNPAIRED) }
            drainEvents()
        }
    }

    /** [connection]'s peer has forgotten us. */
    internal fun unpairedByPeer(peer: ByteArray) {
        val key = keyId(peer)
        val open = synchronized(lock) {
            try {
                paired.remove(peer.copyOf())
            } catch (_: Exception) {
                // Not on disk: the peer has no key any more, so a left-over entry opens nothing.
            }
            connectionsOf(key)
        }
        open.forEach { it.close(CloseReason.UNPAIRED) }
        post { listener.onUnpaired(peer.copyOf()) }
    }

    /** Closes everything; new connections are refused from now on. */
    fun stop() {
        val (all, left) = synchronized(lock) {
            stopped = true
            (pending.toList() + controls.values + audios.values) to leaving.keys.toList().also { leaving.clear() }
        }
        all.forEach { it.close(CloseReason.LOCAL_CLOSE) }
        left.forEach { it.close() }
    }

    /** The session for unsolicited messages to one initiator: the one it asked for, otherwise IP if there is one, otherwise BLE. */
    fun activeSession(initiatorStatic: ByteArray): ControlSession? =
        synchronized(lock) { active[keyId(initiatorStatic)]?.controlSession }

    fun controlSessions(): List<ControlSession> = synchronized(lock) { controls.values.mapNotNull { it.controlSession } }

    /** Unauthenticated connections currently open. */
    val pendingCount: Int get() = synchronized(lock) { pending.size }

    // ------------------------------------------------------------ used by LinkConnection

    internal fun now() = clock.nowMs()

    internal fun awakeNow() = awakeClock.nowMs()

    /** [connection]'s iPhone has a live GATT session, on whatever connection. */
    internal fun hasGattSession(key: String): Boolean = synchronized(lock) { ControlSlot(key, TransportKind.GATT) in controls }

    internal fun responder(pairing: PairingState) = Responder(staticKey, pairing)

    internal fun isPaired(key: ByteArray) = paired.isPaired(key)

    internal fun pairingAttempt() = secrets.attempt()

    internal fun recordPairFailure(attempt: PairingSecrets.Attempt) = secrets.recordFailure(attempt.id)

    /** Result of [authenticate]. */
    internal sealed interface Admission {
        class Admitted(val replaced: LinkConnection?) : Admission
        class Refused(val reason: CloseReason) : Admission
    }

    /**
     * The one place where a connection becomes authenticated: ClientFinished of [session] has verified.
     * Pairing state is checked again here because it may have changed since ClientHello.
     */
    internal fun authenticate(connection: LinkConnection, session: Session, attempt: PairingSecrets.Attempt?): Admission {
        val peer = session.peerStaticKey
        val key = keyId(peer)
        val result = synchronized(lock) {
            if (connection.phase != LinkConnection.Phase.FINISHED) return Admission.Refused(CloseReason.LOCAL_CLOSE)
            if (now() >= connection.handshakeDeadlineMs) return Admission.Refused(CloseReason.HANDSHAKE_TIMEOUT)
            when (session.mode) {
                HandshakeMode.PAIR -> {
                    if (attempt == null || !secrets.consume(attempt.id)) return Admission.Refused(CloseReason.HANDSHAKE_FAILED)
                    paired.add(peer.copyOf())
                }
                HandshakeMode.RESUME -> if (!paired.isPaired(peer.copyOf())) return Admission.Refused(CloseReason.HANDSHAKE_FAILED)
            }
            val channel = checkNotNull(connection.channel)
            if (channel == Channel.AUDIO && controlsOf(key).isEmpty()) return Admission.Refused(CloseReason.AUDIO_WITHOUT_CONTROL)

            pending.remove(connection)
            val slot = ControlSlot(key, connection.kind)
            val replaced = if (channel == Channel.CONTROL) controls.put(slot, connection) else audios.put(slot, connection)
            // It asked on the old session; a new one is like any other until it asks again.
            if (channel == Channel.CONTROL) preferred.remove(key, connection.kind)
            if (replaced != null) replaced.phase = LinkConnection.Phase.CLOSED
            connection.established(key, session)
            if (session.mode == HandshakeMode.PAIR) post { listener.onPaired(peer.copyOf()) }
            if (replaced != null) postClosed(replaced, CloseReason.REPLACED)
            connection.controlSession?.let { s -> post { listener.onSessionOpened(s) } }
            connection.audioSession?.let { s -> post { listener.onAudioOpened(s) } }
            updateActive(key, peer)
            Admission.Admitted(replaced)
        }
        return result
    }

    /** Moves [connection] to CLOSED. Returns false if it already was; otherwise the caller must close its transport. */
    internal fun markClosed(connection: LinkConnection, reason: CloseReason, leavingUntilMs: Long? = null): Boolean {
        val dependent: List<LinkConnection>
        synchronized(lock) {
            if (connection.phase == LinkConnection.Phase.CLOSED) return false
            connection.phase = LinkConnection.Phase.CLOSED
            if (leavingUntilMs != null) leaving[connection.transport] = leavingUntilMs
            pending.remove(connection)
            val key = connection.key
            var orphans = emptyList<LinkConnection>()
            if (key != null) {
                val slot = ControlSlot(key, connection.kind)
                if (controls[slot] === connection) {
                    controls.remove(slot)
                    preferred.remove(key, connection.kind)
                    // Audio may not outlive the last control session of its initiator.
                    if (controlsOf(key).isEmpty()) orphans = audiosOf(key)
                } else if (audios[slot] === connection) {
                    audios.remove(slot)
                }
            }
            dependent = orphans
            postClosed(connection, reason)
            if (key != null) connection.controlSession?.let { updateActive(key, it.peerStaticKey) }
        }
        dependent.forEach { it.close(if (reason == CloseReason.UNPAIRED) reason else CloseReason.AUDIO_WITHOUT_CONTROL) }
        return true
    }

    /** The transport of a leaving connection was closed. */
    internal fun left(transport: LinkTransport) {
        synchronized(lock) { leaving.remove(transport) }
    }

    private fun connectionsOf(key: String) = controlsOf(key) + audiosOf(key)

    private fun audiosOf(key: String): List<LinkConnection> = TransportKind.entries.mapNotNull { audios[ControlSlot(key, it)] }

    /** [connection]'s initiator wants unsolicited messages there. */
    internal fun prefer(connection: LinkConnection) {
        synchronized(lock) {
            val key = connection.key ?: return
            if (controls[ControlSlot(key, connection.kind)] !== connection) return
            preferred[key] = connection.kind
            connection.controlSession?.let { updateActive(key, it.peerStaticKey) }
        }
    }

    private fun controlsOf(key: String): List<LinkConnection> =
        listOfNotNull(controls[ControlSlot(key, TransportKind.TCP)], controls[ControlSlot(key, TransportKind.GATT)])

    /** Tells the listener when the active session of an initiator changed. Called under the lock. */
    private fun updateActive(key: String, peer: ByteArray) {
        val now = preferred[key]?.let { controls[ControlSlot(key, it)] } ?: controlsOf(key).firstOrNull() // IP first
        if (active[key] === now) return
        if (now == null) active.remove(key) else active[key] = now
        val session = now?.controlSession
        post { listener.onActiveChanged(peer.copyOf(), session) }
    }

    private fun postClosed(connection: LinkConnection, reason: CloseReason) {
        connection.controlSession?.let { s -> post { listener.onSessionClosed(s, reason) } }
        connection.audioSession?.let { s -> post { listener.onAudioClosed(s, reason) } }
        post { listener.onConnectionClosed(connection.kind, reason) }
    }

    internal fun postRequest(connection: LinkConnection, session: ControlSession, envelope: Envelope) =
        connection.postCounted { if (session.isOpen) listener.onRequest(LinkRequest(session, envelope)) }

    internal fun postResponse(connection: LinkConnection, session: ControlSession, envelope: Envelope) =
        connection.postCounted { if (session.isOpen) listener.onResponse(session, envelope) }

    /** Not kept awake for: sound keeps the CPU busy anyway, and has 50 of these a second. */
    internal fun postAudio(connection: LinkConnection, session: AudioSession, frame: ByteArray) =
        connection.postCounted(events::post) { if (session.isOpen) listener.onAudioFrame(session, frame) }

    /** The CPU stays awake until [event] has run. */
    internal fun post(event: () -> Unit) {
        val hold = keepAwake.begin()
        events.post { hold.use { event() } }
    }

    internal fun drainEvents() = events.drain()

    internal companion object {
        fun keyId(staticKey: ByteArray): String = Base64Url.encode(staticKey)
    }
}

/** What R says in every Pong (`transport.md`). */
object LinkFeatures {
    const val TWO_WAYS = 1
    const val PING_USE = 2
    const val ALL = TWO_WAYS or PING_USE
}

/** At most one authenticated control session, and one audio connection, per initiator and transport kind. */
private data class ControlSlot(val key: String, val kind: TransportKind)

/** Runs events one at a time in posting order on [executor], with no lock held. */
internal class SerialEvents(private val executor: Executor) {
    private val queue = ArrayDeque<() -> Unit>()
    private var running = false

    fun post(event: () -> Unit) {
        synchronized(queue) { queue.addLast(event) }
    }

    fun drain() {
        synchronized(queue) {
            if (running) return
            if (queue.isEmpty()) return
            running = true
        }
        try {
            executor.execute(::runAll)
        } catch (_: RejectedExecutionException) {
            synchronized(queue) { running = false } // shutting down
        }
    }

    private fun runAll() {
        while (true) {
            val event = synchronized(queue) {
                queue.removeFirstOrNull() ?: run {
                    running = false
                    null
                }
            } ?: return
            try {
                event()
            } catch (_: Exception) {
                // A listener bug must not stop the link; nothing about the event may be logged here.
            }
        }
    }
}

/** One connection of any transport. Input methods must be called from one thread at a time. */
class LinkConnection internal constructor(
    private val server: LinkServer,
    val kind: TransportKind,
    internal val transport: LinkTransport,
    openedAtMs: Long,
) {
    internal enum class Phase { NEED_CHANNEL, HELLO, FINISHED, OPEN, CLOSED }

    /** Written only under [LinkServer.lock]. */
    @Volatile
    internal var phase = Phase.NEED_CHANNEL
    internal val handshakeDeadlineMs = openedAtMs + server.limits.handshakeTimeoutMs

    // Awake time from here on.
    private val openedAwakeMs = server.awakeNow()

    @Volatile
    private var lastReceivedMs = openedAwakeMs
    internal val idleDeadlineMs: Long get() = lastReceivedMs + server.limits.idleTimeoutMs

    @Volatile
    private var lastSentMs = openedAwakeMs

    @Volatile
    private var lastPingMs = openedAwakeMs

    /** Quiet in either direction counts: the peer closes too when it hears nothing, so a busy receiver must ping as well. */
    internal val pingDueMs: Long get() = maxOf(minOf(lastSentMs, lastReceivedMs), lastPingMs) + server.limits.pingIntervalMs

    /** Something we sent that the peer must confirm. */
    private class Unconfirmed(val queuedMs: Long, val hold: KeepAwake.Hold) {
        @Volatile
        var sentMs: Long? = null
    }

    /** By request id, in the order of sending. The lock is never held while calling anything else. */
    private val unconfirmed = LinkedHashMap<Long, Unconfirmed>()
    private var over = false // guarded by unconfirmed

    @Volatile
    private var lastProgressMs = openedAwakeMs

    /** Until the handshake is over, so that its limit is kept and the peer's next message is not waited for asleep. */
    private val handshakeHold = server.keepAwake.begin()

    /**
     * When the oldest unconfirmed message has waited too long, or null. What still waits in the transport behind other
     * messages counts from the last time the transport made progress.
     */
    internal val ackDeadlineMs: Long?
        get() = synchronized(unconfirmed) {
            unconfirmed.values.minOfOrNull { (it.sentMs ?: maxOf(it.queuedMs, lastProgressMs)) + server.limits.ackTimeoutMs }
        }

    @Volatile
    internal var channel: Channel? = null
        private set

    // Set once, under the server lock, when authenticated.
    internal var key: String? = null
        private set
    @Volatile
    private var session: Session? = null

    @Volatile
    internal var controlSession: Control? = null
        private set

    @Volatile
    internal var audioSession: Audio? = null
        private set

    private var responder: Responder? = null
    private val pairAttempt = AtomicReference<PairingSecrets.Attempt?>()
    private val inputLock = Any()
    private val sendLock = Any()
    private var queuedEvents = 0

    val isClosed: Boolean get() = phase == Phase.CLOSED

    /** Largest message the peer may send right now. Transports must check declared lengths against it. */
    val maxMessageSize: Int
        get() = if (session != null) server.limits.maxMessage(kind) else server.limits.maxPreAuthMessage

    /** Selects the channel: from the preface on streams, always control on GATT. */
    fun setChannel(selected: Channel) {
        if (kind == TransportKind.L2CAP && selected == Channel.CONTROL) return onViolation() // L2CAP carries audio only
        synchronized(server.lock) {
            if (phase == Phase.CLOSED) return
            check(phase == Phase.NEED_CHANNEL)
            channel = selected
            phase = Phase.HELLO
        }
    }

    /** Consumes one whole message: a handshake message or a record. */
    fun onMessage(message: ByteArray) {
        synchronized(inputLock) {
            try {
                if (phase == Phase.CLOSED) return
                if (message.isEmpty() || message.size > maxMessageSize) return close(CloseReason.PROTOCOL_VIOLATION)
                when (phase) {
                    Phase.HELLO -> readClientHello(message)
                    Phase.FINISHED -> readClientFinished(message)
                    Phase.OPEN -> readRecord(message)
                    Phase.NEED_CHANNEL -> close(CloseReason.PROTOCOL_VIOLATION)
                    Phase.CLOSED -> return
                }
            } catch (_: Exception) {
                // Handshake, record and key errors all end the connection without detail.
                close(if (session == null) CloseReason.HANDSHAKE_FAILED else CloseReason.PROTOCOL_VIOLATION)
            }
        }
        server.drainEvents()
    }

    /** The transport noticed a broken framing or fragmentation rule. */
    fun onViolation() = close(CloseReason.PROTOCOL_VIOLATION)

    /** The transport lost the connection. */
    fun onTransportClosed() = close(CloseReason.PEER_CLOSED)

    internal fun close(reason: CloseReason) {
        val closing = server.markClosed(this, reason)
        settlePairAttempt()
        ended()
        // Also when it was closed already: a connection that is leaving keeps its transport until now.
        transport.close()
        if (!closing) server.left(transport)
        server.drainEvents()
    }

    /** Like [close], but the transport stays open until the peer closes it or the grace period ends. */
    internal fun leave(reason: CloseReason): Boolean =
        server.markClosed(this, reason, server.now() + server.limits.unpairGraceMs).also { ended() }

    /** The phase is CLOSED: nothing is waited for any more. */
    internal fun ended() {
        handshakeHold.close()
        val holds = synchronized(unconfirmed) {
            over = true
            unconfirmed.values.map { it.hold }.also { unconfirmed.clear() }
        }
        holds.forEach { it.close() }
    }

    /** The transport handed something over. */
    internal fun onProgress() {
        lastProgressMs = server.awakeNow()
    }

    /** The peer has a live GATT session on another connection, so it knows that this one is over. */
    internal val isSuperseded: Boolean get() = key.let { it != null && isClosed && server.hasGattSession(it) }

    /** It was a session, not just an attempt. */
    internal val wasSession: Boolean get() = session != null

    /** A pair-mode handshake that ends here without success counts against its secret, once. */
    private fun settlePairAttempt() {
        pairAttempt.getAndSet(null)?.let(server::recordPairFailure)
    }

    // ------------------------------------------------------------ handshake

    private fun readClientHello(message: ByteArray) {
        if (server.now() >= handshakeDeadlineMs) return close(CloseReason.HANDSHAKE_TIMEOUT)
        val attempt = if (channel == Channel.CONTROL) server.pairingAttempt() else null
        val r = server.responder(object : PairingState {
            override fun isPaired(initiatorStatic: ByteArray) = server.isPaired(initiatorStatic)
            override fun pairingSecret() = attempt?.secret
        })
        responder = r
        val flight = try {
            r.readClientHello(message)
        } finally {
            attempt?.secret?.fill(0)
        }
        synchronized(server.lock) {
            if (phase != Phase.HELLO) return // closed while the handshake was being computed
            phase = Phase.FINISHED
            // From here on the peer can get ServerFinished, so every end without success counts against the secret.
            if (r.mode == HandshakeMode.PAIR) pairAttempt.set(attempt)
        }
        if (!transport.send(flight.serverHello) || !transport.send(flight.serverFinished)) {
            pairAttempt.set(null) // ServerFinished was not sent
            close(CloseReason.OVERFLOW)
        }
    }

    private fun readClientFinished(message: ByteArray) {
        val verified = checkNotNull(responder).readClientFinished(message)
        responder = null
        val attempt = pairAttempt.get()
        when (val admission = server.authenticate(this, verified, attempt)) {
            is LinkServer.Admission.Refused -> close(admission.reason)
            is LinkServer.Admission.Admitted -> {
                pairAttempt.set(null)
                handshakeHold.close()
                admission.replaced?.ended()
                admission.replaced?.transport?.close()
                server.onDeadlineAdded()
            }
        }
    }

    /** Called by [LinkServer.authenticate] under the server lock. */
    internal fun established(keyId: String, verified: Session) {
        key = keyId
        session = verified
        server.awakeNow().let {
            lastReceivedMs = it
            lastSentMs = it
            lastPingMs = it
        }
        if (channel == Channel.CONTROL) controlSession = Control(verified.peerStaticKey) else audioSession = Audio(verified.peerStaticKey)
        phase = Phase.OPEN
    }

    // ------------------------------------------------------------ records

    private fun readRecord(message: ByteArray) {
        val plaintext = checkNotNull(session).opener(checkNotNull(channel)).open(message)
        lastReceivedMs = server.awakeNow()
        audioSession?.let { return server.postAudio(this, it, plaintext) }
        val control = checkNotNull(controlSession)
        val envelope = Envelope.parseFrom(plaintext)
        val answered = if (envelope.inReplyTo == 0L) null else synchronized(unconfirmed) { unconfirmed.remove(envelope.inReplyTo) }
        try {
            dispatch(control, envelope)
        } finally {
            answered?.hold?.close() // the event holds the CPU itself now
        }
    }

    private fun dispatch(control: Control, envelope: Envelope) {
        if (envelope.requestId == 0L && envelope.inReplyTo == 0L) {
            // Never answer an Error with an Error.
            if (!envelope.hasError()) control.send(Envelope.newBuilder().setError(INVALID_REQUEST_ID))
            return
        }
        when (envelope.payloadCase) {
            Envelope.PayloadCase.PING -> {
                if (envelope.ping.use) server.prefer(this)
                val pong = Pong.newBuilder().setPingSentAtMs(envelope.ping.sentAtMs).setFeatures(LinkFeatures.ALL)
                control.send(Envelope.newBuilder().setInReplyTo(envelope.requestId).setPong(pong))
            }
            // Payload kinds from a newer peer are ignored; a Pong did its work by arriving.
            Envelope.PayloadCase.PAYLOAD_NOT_SET, Envelope.PayloadCase.PONG, null -> Unit
            Envelope.PayloadCase.UNPAIR -> if (envelope.inReplyTo == 0L) server.unpairedByPeer(control.peerStaticKey)
            Envelope.PayloadCase.ACK, Envelope.PayloadCase.ERROR -> server.postResponse(this, control, envelope)
            else ->
                if (envelope.inReplyTo != 0L) server.postResponse(this, control, envelope)
                else server.postRequest(this, control, envelope)
        }
    }

    /** Posts an event, closing the connection if too many of its events are waiting. */
    internal fun postCounted(post: (() -> Unit) -> Unit = server::post, event: () -> Unit) {
        val accepted = synchronized(sendLock) {
            if (queuedEvents >= server.limits.maxQueuedEvents) false else true.also { queuedEvents++ }
        }
        if (!accepted) return close(CloseReason.OVERFLOW)
        post {
            synchronized(sendLock) { queuedEvents-- }
            event()
        }
    }

    /** [confirmed]: the request id, if the peer must confirm it. */
    private fun sendRecord(plaintext: ByteArray, confirmed: Long? = null): Boolean {
        if (plaintext.size > minOf(Records.MAX_PLAINTEXT_SIZE, server.limits.maxMessage(kind) - Records.OVERHEAD)) return false
        val waiting = confirmed?.let { Unconfirmed(server.awakeNow(), server.keepAwake.begin()) }
        val queued = synchronized(sendLock) {
            if (phase != Phase.OPEN) {
                waiting?.hold?.close()
                return false
            }
            lastSentMs = server.awakeNow()
            // Before it is sent: the Ack may come while we are still here.
            if (waiting != null && !expect(confirmed, waiting)) return false
            // Sealing and queuing must not be separated: the peer requires consecutive counters.
            transport.send(checkNotNull(session).sealer(checkNotNull(channel)).seal(plaintext)) { waiting?.sentMs = server.awakeNow() }
        }
        if (!queued) close(CloseReason.OVERFLOW)
        else if (waiting != null && kind == TransportKind.GATT) server.onDeadlineAdded()
        return queued
    }

    private fun expect(id: Long, waiting: Unconfirmed): Boolean {
        val expected = synchronized(unconfirmed) { (!over).also { if (it) unconfirmed[id] = waiting } }
        if (!expected) waiting.hold.close()
        return expected
    }

    internal fun ping(nowMs: Long) {
        lastPingMs = nowMs
        controlSession?.send(Envelope.newBuilder().setPing(Ping.newBuilder().setSentAtMs(nowMs)))
    }

    /** TCP: silence while we slept says nothing about the peer. A Ping is due, and 45 s for anything to come. */
    internal fun afterSleep(nowMs: Long) {
        lastReceivedMs = nowMs
        lastSentMs = minOf(lastSentMs, nowMs - server.limits.pingIntervalMs)
        lastPingMs = minOf(lastPingMs, nowMs - server.limits.pingIntervalMs)
    }

    internal fun sendUnpair(): Boolean = controlSession?.send(Envelope.newBuilder().setUnpair(Unpair.getDefaultInstance())) != null

    private companion object {
        /**
         * Pushes that the peer always confirms. Not ContactsPage, which it may ignore (`sync.md`), and nothing that is
         * sent again in full on the next session anyway.
         */
        fun needsAck(envelope: Envelope): Boolean = envelope.inReplyTo == 0L && when (envelope.payloadCase) {
            Envelope.PayloadCase.SMS_RECEIVED, Envelope.PayloadCase.SMS_STATUS, Envelope.PayloadCase.CALL_LOG_PAGE,
            Envelope.PayloadCase.MMS_PAGE,
            -> true
            else -> false
        }

        val INVALID_REQUEST_ID: ProtoError = ProtoError.newBuilder().setCode(ProtoError.Code.INVALID_ARGUMENT).setDetail("request_id is 0").build()
    }

    internal inner class Control(peer: ByteArray) : ControlSession {
        private val peerKey = peer.copyOf()
        private val ids = AtomicLong()
        override val peerStaticKey: ByteArray get() = peerKey.copyOf()
        override val kind: TransportKind get() = this@LinkConnection.kind
        override val isOpen: Boolean get() = phase == Phase.OPEN

        override fun send(envelope: Envelope.Builder): Long? {
            val id = ids.incrementAndGet()
            val built = envelope.setRequestId(id).build()
            return if (sendRecord(built.toByteArray(), id.takeIf { needsAck(built) })) id else null
        }

        override fun sendRaw(envelope: Envelope): Boolean = sendRecord(envelope.toByteArray())

        override fun close() = this@LinkConnection.close(CloseReason.LOCAL_CLOSE)
    }

    internal inner class Audio(peer: ByteArray) : AudioSession {
        private val peerKey = peer.copyOf()
        override val peerStaticKey: ByteArray get() = peerKey.copyOf()
        override val kind: TransportKind get() = this@LinkConnection.kind
        override val isOpen: Boolean get() = phase == Phase.OPEN

        override fun send(frame: ByteArray): Boolean = sendRecord(frame)

        override fun close() = this@LinkConnection.close(CloseReason.LOCAL_CLOSE)
    }
}
