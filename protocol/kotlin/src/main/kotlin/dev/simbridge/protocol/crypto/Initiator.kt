package dev.simbridge.protocol.crypto

import dev.simbridge.protocol.crypto.HandshakeException.Reason

/**
 * Initiator (iPhone) side of one handshake. Single use; call in order:
 * [clientHello] → [readServerHello] → [readServerFinished], then send [Finished.clientFinished].
 * Any [HandshakeException] is final: close the connection.
 *
 * @param staticKey the initiator's static key `s_I`.
 * @param responderStatic `S_R` from the pairing QR (SEC1 uncompressed).
 * @param mode [HandshakeMode.PAIR] requires [pairingSecret] (16 bytes); [HandshakeMode.RESUME] forbids it.
 * @param ephemeral `e_I`; inject only in tests.
 * @param nonce `nonce_I` (32 bytes); inject only in tests.
 */
class Initiator(
    private val staticKey: StaticKeyAgreement,
    responderStatic: ByteArray,
    private val mode: HandshakeMode,
    pairingSecret: ByteArray? = null,
    ephemeral: StaticKeyAgreement = SoftwareKeyAgreement.generate(),
    nonce: ByteArray = Wire.randomNonce(),
) {
    /** Result of a successful handshake. */
    class Finished internal constructor(private val message: ByteArray, val session: Session) {
        /** The ClientFinished message to send to the responder. */
        val clientFinished: ByteArray
            get() = message.copyOf()
    }

    private enum class State { START, AWAIT_SERVER_HELLO, AWAIT_SERVER_FINISHED, DONE, FAILED }

    private var ephemeral: StaticKeyAgreement? = ephemeral
    private val responderStatic = responderStatic.copyOf()
    private val pairingSecret = pairingSecret?.copyOf()
    private val nonce = nonce.copyOf()
    private var state = State.START
    private var clientHello: ByteArray? = null
    private var schedule: KeySchedule? = null

    init {
        require(P256.isValidPublicKey(this.responderStatic)) { "invalid responder static key" }
        when (mode) {
            HandshakeMode.PAIR -> require(this.pairingSecret?.size == Wire.PAIRING_SECRET_SIZE) {
                "pair mode needs a ${Wire.PAIRING_SECRET_SIZE}-byte pairing secret"
            }
            HandshakeMode.RESUME -> require(this.pairingSecret == null) { "resume mode takes no pairing secret" }
        }
        require(this.nonce.size == Wire.NONCE_SIZE) { "nonce must be ${Wire.NONCE_SIZE} bytes" }
    }

    /** Builds ClientHello (165 bytes). */
    fun clientHello(): ByteArray {
        check(state == State.START) { "clientHello() called in state $state" }
        val eI = checkNotNull(ephemeral).publicKey
        val sI = staticKey.publicKey
        require(eI.size == P256.PUBLIC_KEY_SIZE && sI.size == P256.PUBLIC_KEY_SIZE) { "public keys must be 65 bytes" }
        val message = byteArrayOf(Wire.CLIENT_HELLO, Wire.VERSION, mode.wire) + eI + sI + nonce
        clientHello = message
        state = State.AWAIT_SERVER_HELLO
        return message.copyOf()
    }

    /** Consumes ServerHello and derives the handshake keys. */
    fun readServerHello(serverHello: ByteArray) {
        check(state == State.AWAIT_SERVER_HELLO) { "readServerHello() called in state $state" }
        failOnError {
            if (serverHello.size < 2 || serverHello[0] != Wire.SERVER_HELLO) throw HandshakeException(Reason.MALFORMED_MESSAGE)
            if (serverHello[1] != Wire.VERSION) throw HandshakeException(Reason.UNSUPPORTED_VERSION)
            if (serverHello.size != Wire.SERVER_HELLO_SIZE) throw HandshakeException(Reason.MALFORMED_MESSAGE)
            val eR = serverHello.copyOfRange(2, 2 + P256.PUBLIC_KEY_SIZE)
            requireValidPoint(eR)

            val e = checkNotNull(ephemeral)
            val th = KeySchedule.transcriptHash(checkNotNull(clientHello), serverHello, responderStatic)
            schedule = KeySchedule(
                th = th,
                dh1 = requireAgreement(e.agree(eR)),
                dh2 = requireAgreement(e.agree(responderStatic)),
                dh3 = requireAgreement(staticKey.agree(eR)),
                pairingSecret = pairingSecret,
            )
            ephemeral = null
            state = State.AWAIT_SERVER_FINISHED
        }
    }

    /** Verifies ServerFinished; on success returns ClientFinished and the session. */
    fun readServerFinished(serverFinished: ByteArray): Finished {
        check(state == State.AWAIT_SERVER_FINISHED) { "readServerFinished() called in state $state" }
        return failOnError {
            if (serverFinished.size != Wire.FINISHED_SIZE || serverFinished[0] != Wire.SERVER_FINISHED) {
                throw HandshakeException(Reason.MALFORMED_MESSAGE)
            }
            val ks = checkNotNull(schedule)
            if (!macEquals(ks.macR, serverFinished.copyOfRange(1, Wire.FINISHED_SIZE))) {
                throw HandshakeException(Reason.BAD_FINISHED_MAC)
            }
            val session = Session(Session.Role.INITIATOR, ks, mode, responderStatic)
            schedule = null
            state = State.DONE
            Finished(byteArrayOf(Wire.CLIENT_FINISHED) + ks.macI, session)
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
