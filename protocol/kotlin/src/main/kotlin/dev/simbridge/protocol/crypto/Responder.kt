package dev.simbridge.protocol.crypto

import dev.simbridge.protocol.crypto.HandshakeException.Reason

/** The responder's view of pairing, consulted while reading ClientHello. */
interface PairingState {
    /** True if [initiatorStatic] (SEC1 uncompressed) belongs to a paired initiator. */
    fun isPaired(initiatorStatic: ByteArray): Boolean

    /** The current unexpired 16-byte pairing secret, or null if pairing is not open. */
    fun pairingSecret(): ByteArray?
}

/**
 * Responder (Android) side of one handshake. Single use; call in order:
 * [readClientHello] → send [ServerFlight.serverHello] then [ServerFlight.serverFinished] →
 * [readClientFinished]. Any [HandshakeException] is final: close the connection without replying.
 *
 * After a successful [HandshakeMode.PAIR] handshake the caller must store [Session.peerStaticKey]
 * as paired and burn the pairing secret. To count failed pair attempts, check [mode] when a
 * [HandshakeException] is thrown.
 *
 * @param staticKey the responder's static key `s_R`.
 * @param ephemeral `e_R`; inject only in tests.
 * @param nonce `nonce_R` (32 bytes); inject only in tests.
 */
class Responder(
    private val staticKey: StaticKeyAgreement,
    private val pairing: PairingState,
    ephemeral: StaticKeyAgreement = SoftwareKeyAgreement.generate(),
    nonce: ByteArray = Wire.randomNonce(),
) {
    /** ServerHello and ServerFinished, to be sent in this order. */
    class ServerFlight internal constructor(private val hello: ByteArray, private val finished: ByteArray) {
        val serverHello: ByteArray
            get() = hello.copyOf()
        val serverFinished: ByteArray
            get() = finished.copyOf()
    }

    private enum class State { AWAIT_CLIENT_HELLO, AWAIT_CLIENT_FINISHED, DONE, FAILED }

    private var ephemeral: StaticKeyAgreement? = ephemeral
    private val nonce = nonce.copyOf()
    private var state = State.AWAIT_CLIENT_HELLO
    private var schedule: KeySchedule? = null
    private var initiatorStatic: ByteArray? = null

    /** The mode requested by the initiator, once a well-formed ClientHello has been parsed. */
    var mode: HandshakeMode? = null
        private set

    init {
        require(this.nonce.size == Wire.NONCE_SIZE) { "nonce must be ${Wire.NONCE_SIZE} bytes" }
    }

    /** Validates ClientHello and returns the server's two messages. */
    fun readClientHello(clientHello: ByteArray): ServerFlight {
        check(state == State.AWAIT_CLIENT_HELLO) { "readClientHello() called in state $state" }
        return failOnError {
            val ch = clientHello.copyOf()
            if (ch.size < 3 || ch[0] != Wire.CLIENT_HELLO) throw HandshakeException(Reason.MALFORMED_MESSAGE)
            if (ch[1] != Wire.VERSION) throw HandshakeException(Reason.UNSUPPORTED_VERSION)
            val requested = Wire.modeOf(ch[2]) ?: throw HandshakeException(Reason.UNSUPPORTED_MODE)
            if (ch.size != Wire.CLIENT_HELLO_SIZE) throw HandshakeException(Reason.MALFORMED_MESSAGE)
            mode = requested

            val eI = ch.copyOfRange(3, 3 + P256.PUBLIC_KEY_SIZE)
            val sI = ch.copyOfRange(3 + P256.PUBLIC_KEY_SIZE, 3 + 2 * P256.PUBLIC_KEY_SIZE)
            requireValidPoint(eI)
            requireValidPoint(sI)

            val secret = when (requested) {
                HandshakeMode.RESUME -> {
                    if (!pairing.isPaired(sI.copyOf())) throw HandshakeException(Reason.UNKNOWN_INITIATOR)
                    null
                }
                HandshakeMode.PAIR -> {
                    val s = pairing.pairingSecret()?.copyOf() ?: throw HandshakeException(Reason.PAIRING_NOT_OPEN)
                    check(s.size == Wire.PAIRING_SECRET_SIZE) { "pairing secret must be ${Wire.PAIRING_SECRET_SIZE} bytes" }
                    s
                }
            }

            val e = checkNotNull(ephemeral)
            val eR = e.publicKey
            val sR = staticKey.publicKey
            require(eR.size == P256.PUBLIC_KEY_SIZE && sR.size == P256.PUBLIC_KEY_SIZE) { "public keys must be 65 bytes" }
            val serverHello = byteArrayOf(Wire.SERVER_HELLO, Wire.VERSION) + eR + nonce

            val ks = KeySchedule(
                th = KeySchedule.transcriptHash(ch, serverHello, sR),
                dh1 = requireAgreement(e.agree(eI)),
                dh2 = requireAgreement(staticKey.agree(eI)),
                dh3 = requireAgreement(e.agree(sI)),
                pairingSecret = secret,
            )
            secret?.fill(0)
            ephemeral = null
            schedule = ks
            initiatorStatic = sI
            state = State.AWAIT_CLIENT_FINISHED
            ServerFlight(serverHello, byteArrayOf(Wire.SERVER_FINISHED) + ks.macR)
        }
    }

    /** Verifies ClientFinished and returns the session. */
    fun readClientFinished(clientFinished: ByteArray): Session {
        check(state == State.AWAIT_CLIENT_FINISHED) { "readClientFinished() called in state $state" }
        return failOnError {
            if (clientFinished.size != Wire.FINISHED_SIZE || clientFinished[0] != Wire.CLIENT_FINISHED) {
                throw HandshakeException(Reason.MALFORMED_MESSAGE)
            }
            val ks = checkNotNull(schedule)
            if (!macEquals(ks.macI, clientFinished.copyOfRange(1, Wire.FINISHED_SIZE))) {
                throw HandshakeException(Reason.BAD_FINISHED_MAC)
            }
            val session = Session(Session.Role.RESPONDER, ks, checkNotNull(mode), checkNotNull(initiatorStatic))
            schedule = null
            state = State.DONE
            session
        }
    }

    private inline fun <T> failOnError(block: () -> T): T =
        try {
            block()
        } catch (e: Throwable) {
            state = State.FAILED
            schedule = null
            ephemeral = null
            throw e
        }
}
