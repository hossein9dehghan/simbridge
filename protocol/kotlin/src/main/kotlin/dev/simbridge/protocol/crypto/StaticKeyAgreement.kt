package dev.simbridge.protocol.crypto

/**
 * A P-256 key that can only be used for ECDH, so the private key may live in hardware
 * (Android Keystore `PURPOSE_AGREE_KEY`, Secure Enclave). The handshake touches static keys
 * exclusively through this interface; ephemeral keys use it too.
 */
interface StaticKeyAgreement {
    /** This key's public half, SEC1 uncompressed (65 bytes). */
    val publicKey: ByteArray

    /**
     * ECDH with [peerPublic] (SEC1 uncompressed, 65 bytes). Returns the 32-byte shared X coordinate.
     * Implementations must reject points that are not on P-256.
     */
    fun agree(peerPublic: ByteArray): ByteArray
}
