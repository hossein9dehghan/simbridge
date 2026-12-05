package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.crypto.hex
import dev.simbridge.protocol.v1.Envelope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

class FakeClock(@Volatile var ms: Long = 1_000_000) : LinkClock {
    override fun nowMs() = ms
}

class MemoryPairedKeys : PairedKeys {
    val keys: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    var failAdd = false
    var failRemove = false
    override fun isPaired(initiatorStatic: ByteArray) = initiatorStatic.hex() in keys
    override fun add(initiatorStatic: ByteArray) {
        if (failAdd) throw java.io.IOException("disk full")
        keys.add(initiatorStatic.hex())
    }

    override fun remove(initiatorStatic: ByteArray) {
        if (failRemove) throw java.io.IOException("disk full")
        keys.remove(initiatorStatic.hex())
    }
}

class RecordingListener : LinkListener {
    val log = CopyOnWriteArrayList<String>()
    val sessions = CopyOnWriteArrayList<ControlSession>()
    val audioSessions = CopyOnWriteArrayList<AudioSession>()
    val requests = CopyOnWriteArrayList<LinkRequest>()
    val responses = CopyOnWriteArrayList<Envelope>()
    val audioFrames = CopyOnWriteArrayList<ByteArray>()
    val actives = CopyOnWriteArrayList<TransportKind?>()
    val closes = CopyOnWriteArrayList<CloseReason>()
    var onRequest: (LinkRequest) -> Unit = {}

    override fun onPaired(peerStaticKey: ByteArray) {
        log += "paired"
    }

    override fun onSessionOpened(session: ControlSession) {
        sessions += session
        log += "open ${session.kind}"
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        actives += session?.kind
        log += "active ${session?.kind ?: "none"}"
    }

    override fun onRequest(request: LinkRequest) {
        requests += request
        log += "request ${request.envelope.payloadCase}"
        onRequest.invoke(request)
    }

    override fun onResponse(session: ControlSession, envelope: Envelope) {
        responses += envelope
        log += "response ${envelope.payloadCase}"
    }

    override fun onSessionClosed(session: ControlSession, reason: CloseReason) {
        log += "close ${session.kind} $reason"
    }

    override fun onAudioOpened(session: AudioSession) {
        audioSessions += session
        log += "audio open"
    }

    override fun onAudioFrame(session: AudioSession, frame: ByteArray) {
        audioFrames += frame
    }

    override fun onAudioClosed(session: AudioSession, reason: CloseReason) {
        log += "audio close $reason"
    }

    override fun onUnpaired(peerStaticKey: ByteArray) {
        log += "unpaired"
    }

    override fun onConnectionClosed(kind: TransportKind, reason: CloseReason) {
        closes += reason
    }
}

/** Collects what R sends. */
class MemoryTransport : LinkTransport {
    val sent = ArrayDeque<ByteArray>()
    var closed = false
    var refuse = false
    override fun send(message: ByteArray): Boolean {
        if (closed || refuse) return false
        sent.addLast(message)
        return true
    }

    override fun close() {
        closed = true
    }
}

/** Counts holds. */
class CountingAwake : KeepAwake {
    val holds = CopyOnWriteArrayList<java.util.concurrent.atomic.AtomicInteger>()
    val open get() = holds.count { it.get() == 0 }
    override fun begin(): KeepAwake.Hold {
        val closed = java.util.concurrent.atomic.AtomicInteger()
        holds += closed
        return KeepAwake.Hold { closed.incrementAndGet() }
    }
}

class World(limits: LinkLimits = LinkLimits()) {
    val clock = FakeClock()

    /** Stands still in [sleep]. */
    var sleptMs = 0L
    val awake = CountingAwake()
    val rKey = SoftwareKeyAgreement.generate()
    val paired = MemoryPairedKeys()
    val secrets = PairingSecrets(clock, wallClockMs = { 1_800_000_000_123 })
    val listener = RecordingListener()
    val server = LinkServer(rKey, paired, secrets, clock, listener, limits, awakeClock = { clock.ms - sleptMs }, keepAwake = awake)

    fun sleep(ms: Long) {
        clock.ms += ms
        sleptMs += ms
    }

    fun pairedPhone(): SoftwareKeyAgreement = SoftwareKeyAgreement.generate().also { paired.add(it.publicKey) }

    fun phone(
        key: SoftwareKeyAgreement,
        mode: HandshakeMode = HandshakeMode.RESUME,
        secret: ByteArray? = null,
        kind: TransportKind = TransportKind.TCP,
        channel: Channel = Channel.CONTROL,
    ) = Phone(this, key, mode, secret, kind, channel)

    /** A fully authenticated phone. */
    fun connected(key: SoftwareKeyAgreement, kind: TransportKind = TransportKind.TCP, channel: Channel = Channel.CONTROL) =
        phone(key, kind = kind, channel = channel).also { it.handshake() }
}

/** The iPhone: drives the Kotlin Initiator against one [LinkConnection]. */
class Phone(
    world: World,
    key: SoftwareKeyAgreement,
    mode: HandshakeMode,
    secret: ByteArray?,
    kind: TransportKind,
    val channel: Channel,
    responderStatic: ByteArray = world.rKey.publicKey,
) {
    val transport = MemoryTransport()
    val connection: LinkConnection? = world.server.connect(kind, transport)
    val initiator = Initiator(key, responderStatic, mode, secret)
    lateinit var session: Session

    init {
        connection?.setChannel(channel)
    }

    val closed: Boolean get() = transport.closed

    fun send(message: ByteArray) = connection!!.onMessage(message)

    /** ClientHello, then everything up to a ready ClientFinished; null if R did not answer. */
    fun hello(): ByteArray? {
        send(initiator.clientHello())
        if (transport.sent.size < 2) return null
        initiator.readServerHello(transport.sent.removeFirst())
        val finished = initiator.readServerFinished(transport.sent.removeFirst())
        session = finished.session
        return finished.clientFinished
    }

    fun handshake() = send(checkNotNull(hello()) { "no answer to ClientHello" })

    fun seal(envelope: Envelope): ByteArray = session.sealer(Channel.CONTROL).seal(envelope.toByteArray())

    fun sendEnvelope(build: Envelope.Builder.() -> Unit) = send(seal(Envelope.newBuilder().apply(build).build()))

    fun receive(): Envelope = Envelope.parseFrom(session.opener(Channel.CONTROL).open(transport.sent.removeFirst()))
}

fun assertLinkFails(reason: LinkException.Reason, block: () -> Unit) {
    assertEquals(reason, assertThrows(LinkException::class.java) { block() }.reason)
}

fun eventually(what: String = "condition", timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!condition()) {
        assertTrue(System.nanoTime() < end) { "timed out waiting for $what" }
        Thread.sleep(5)
    }
}
