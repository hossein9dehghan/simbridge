package dev.simbridge.remote

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkLimits
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.PairedKeys
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.remote.ble.BleConnector
import dev.simbridge.remote.ble.QueuedCentral
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.LinkClient
import dev.simbridge.remote.link.LinkNote
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.pairing.PairingBook
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.wifi.WifiConnector
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom

/** A SIM phone: the real LinkServer, with fake time. */
class SimSide(private val loop: FakeLoop, limits: LinkLimits = LinkLimits()) : LinkListener {
    val key = SoftwareKeyAgreement.generate()
    val deviceId = ByteArray(16).also(SecureRandom()::nextBytes)
    val paired = HashSet<String>()
    private fun name(key: ByteArray) = key.joinToString("") { "%02x".format(it) }
    private val store = object : PairedKeys {
        override fun isPaired(initiatorStatic: ByteArray) = name(initiatorStatic) in paired
        override fun add(initiatorStatic: ByteArray) {
            paired += name(initiatorStatic)
        }

        override fun remove(initiatorStatic: ByteArray) {
            paired -= name(initiatorStatic)
        }
    }
    private val clock = LinkClock(loop::nowMs)
    val secrets = PairingSecrets(clock)
    val server = LinkServer(key, store, secrets, clock, this, limits)
    val sessions = ArrayList<ControlSession>()
    val requests = ArrayList<LinkRequest>()
    val responses = ArrayList<Envelope>()
    val ended = ArrayList<Pair<TransportKind, CloseReason>>()
    var answers: (LinkRequest) -> Unit = { it.ack() }
    var unpaired = 0

    fun code(): String {
        val offer = secrets.open()
        return PairUrl(key.publicKey, deviceId, offer.secret, offer.expiresAtUnixSeconds).build()
    }

    /** LinkTimer, in fake time. */
    fun poll() = server.poll()

    override fun onSessionOpened(session: ControlSession) {
        sessions += session
    }

    override fun onSessionClosed(session: ControlSession, reason: CloseReason) {
        sessions -= session
        ended += session.kind to reason
    }

    override fun onRequest(request: LinkRequest) {
        requests += request
        answers(request)
    }

    override fun onResponse(session: ControlSession, envelope: Envelope) {
        responses += envelope
    }

    override fun onUnpaired(peerStaticKey: ByteArray) {
        unpaired++
    }

    val active: ControlSession? get() = sessions.firstOrNull()?.let { server.activeSession(it.peerStaticKey) }
}

/** The second phone's link with everything around it in memory. */
class World(val directory: File = Files.createTempDirectory("remote").toFile()) {
    val loop = FakeLoop()
    val sim = SimSide(loop)
    val port = MemoryPort(loop)
    val wifi = MemoryWifi(loop)
    val keys = MemoryKeys()
    val book = PairingBook(AtomicTextFile(File(directory, "phones")))
    var asleep = 0L
    val central = QueuedCentral(loop, port) { it() }
    val ble = BleConnector(loop, central)
    val client = LinkClient(loop, ble, WifiConnector(loop, wifi, wifi), book, keys, sleptMs = { asleep }, random = { 0.0 })
    val messages = ArrayList<Incoming>()
    val notes = ArrayList<LinkNote>()
    val forgotten = ArrayList<Pair<SimPhone, Boolean>>()
    val states = ArrayList<RemoteState>()
    val state get() = client.state

    init {
        port.phones["AA:1"] = MemoryPort.Phone(sim.server)
        client.begin(object : LinkClient.Listener {
            override fun onState(state: RemoteState) {
                states += state
            }

            override fun onMessage(message: Incoming) {
                messages += message
            }

            override fun onNote(note: LinkNote) {
                notes += note
            }

            override fun onForgotten(phone: SimPhone, byPhone: Boolean) {
                forgotten += phone to byPhone
            }
        })
        client.start()
        loop.run()
    }

    fun after(ms: Long) {
        // The phone's timer and beacons come every second.
        var left = ms
        while (left > 0) {
            val step = minOf(1_000, left)
            loop.advance(step)
            sim.poll()
            port.beacon()
            left -= step
        }
        loop.run()
    }

    fun pair(code: String = sim.code()): PairingProblem? {
        var result: PairingProblem? = PairingProblem.BUSY
        var done = false
        client.pair(code) {
            result = it
            done = true
        }
        var waited = 0
        while (!done && waited++ < 100) after(1_000)
        check(done)
        return result
    }

    fun pairedWorld() = apply { check(pair() == null) }
    fun send(build: Envelope.Builder.() -> Unit): Envelope.Builder = Envelope.newBuilder().apply(build)
}
