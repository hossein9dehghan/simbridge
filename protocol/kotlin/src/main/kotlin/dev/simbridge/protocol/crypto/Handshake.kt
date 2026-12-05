package dev.simbridge.protocol.crypto

import java.security.MessageDigest
import java.security.SecureRandom

/** Handshake mode, carried in ClientHello. */
enum class HandshakeMode(internal val wire: Byte) {
    /** First connection after scanning the QR; authenticated by the pairing secret. */
    PAIR(0x01),

    /** Reconnection of an already paired initiator. */
    RESUME(0x02),
}

/**
 * The handshake failed. The connection must be closed without telling the peer why;
 * [reason] is for local logs and tests only.
 */
class HandshakeException(val reason: Reason) : Exception("handshake failed: $reason") {
    /** Why the handshake failed. */
    enum class Reason {
        /** Wrong length or message type byte. */
        MALFORMED_MESSAGE,
        UNSUPPORTED_VERSION,
        UNSUPPORTED_MODE,
        /** A public key in the message is not a valid P-256 point. */
        INVALID_PUBLIC_KEY,
        /** Resume mode with an initiator static key that is not paired. */
        UNKNOWN_INITIATOR,
        /** Pair mode while no unexpired pairing secret exists. */
        PAIRING_NOT_OPEN,
        /** The peer's Finished MAC did not verify (wrong key, wrong pairing secret, tampering). */
        BAD_FINISHED_MAC,
    }
}

internal object Wire {
    const val VERSION: Byte = 0x01

    const val CLIENT_HELLO: Byte = 0x01
    const val SERVER_HELLO: Byte = 0x02
    const val SERVER_FINISHED: Byte = 0x03
    const val CLIENT_FINISHED: Byte = 0x04

    const val NONCE_SIZE = 32
    const val MAC_SIZE = 32
    const val PAIRING_SECRET_SIZE = 16

    const val CLIENT_HELLO_SIZE = 3 + 2 * P256.PUBLIC_KEY_SIZE + NONCE_SIZE // 165
    const val SERVER_HELLO_SIZE = 2 + P256.PUBLIC_KEY_SIZE + NONCE_SIZE // 99
    const val FINISHED_SIZE = 1 + MAC_SIZE // 33

    fun modeOf(wire: Byte): HandshakeMode? = HandshakeMode.entries.firstOrNull { it.wire == wire }

    fun randomNonce(): ByteArray = ByteArray(NONCE_SIZE).also { SecureRandom().nextBytes(it) }
}

/** Everything derived from one handshake, per the key schedule in crypto.md. */
internal class KeySchedule(
    val th: ByteArray,
    val dh1: ByteArray,
    val dh2: ByteArray,
    val dh3: ByteArray,
    pairingSecret: ByteArray?,
) {
    val prk: ByteArray
    val fkR: ByteArray
    val fkI: ByteArray
    val macR: ByteArray
    val macI: ByteArray
    val sessionId: ByteArray

    init {
        val ikm = if (pairingSecret == null) dh1 + dh2 + dh3 else dh1 + dh2 + dh3 + pairingSecret
        prk = Hkdf.extract(th, ikm)
        ikm.fill(0)
        fkR = expand("finished R", 32)
        fkI = expand("finished I", 32)
        macR = hmacSha256(fkR, th)
        macI = hmacSha256(fkI, th)
        sessionId = expand("session id", 16)
    }

    fun key(channel: Channel, direction: Direction): ByteArray =
        expand("${channel.label} ${direction.label}", 32)

    private fun expand(label: String, length: Int) =
        Hkdf.expand(prk, "SimBridge-v1 $label".toByteArray(Charsets.US_ASCII), length)

    companion object {
        private val TH_LABEL = "SimBridge-v1 handshake".toByteArray(Charsets.US_ASCII)

        fun transcriptHash(clientHello: ByteArray, serverHello: ByteArray, responderStatic: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(TH_LABEL)
            digest.update(clientHello)
            digest.update(serverHello)
            digest.update(responderStatic)
            return digest.digest()
        }
    }
}

internal fun requireValidPoint(key: ByteArray) {
    if (!P256.isValidPublicKey(key)) throw HandshakeException(HandshakeException.Reason.INVALID_PUBLIC_KEY)
}

internal fun requireAgreement(secret: ByteArray): ByteArray {
    check(secret.size == P256.SHARED_SECRET_SIZE) { "StaticKeyAgreement.agree returned ${secret.size} bytes" }
    return secret
}

/** Constant-time comparison of a received MAC against the expected one. */
internal fun macEquals(expected: ByteArray, received: ByteArray): Boolean = MessageDigest.isEqual(expected, received)
