package dev.simbridge.protocol.crypto

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPrivateKeySpec
import javax.crypto.KeyAgreement

/**
 * [StaticKeyAgreement] backed by an in-memory JCA key. Used for ephemeral keys and in tests;
 * long-term keys should come from Android Keystore / Secure Enclave instead.
 */
class SoftwareKeyAgreement(private val privateKey: PrivateKey, publicKey: ECPublicKey) : StaticKeyAgreement {
    private val encodedPublic = P256.encodePublicKey(publicKey)

    override val publicKey: ByteArray
        get() = encodedPublic.copyOf()

    override fun agree(peerPublic: ByteArray): ByteArray {
        val peer = P256.decodePublicKey(peerPublic)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peer, true)
        val secret = agreement.generateSecret()
        check(secret.size == P256.SHARED_SECRET_SIZE) { "unexpected ECDH output length ${secret.size}" }
        return secret
    }

    companion object {
        /** Generates a fresh P-256 key pair. */
        fun generate(random: SecureRandom = SecureRandom()): SoftwareKeyAgreement {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"), random)
            val pair = generator.generateKeyPair()
            return SoftwareKeyAgreement(pair.private, pair.public as ECPublicKey)
        }

        /**
         * Wraps a raw 32-byte private scalar. JCA cannot derive the public key, so the caller passes
         * the matching [publicKey] (SEC1 uncompressed); a mismatch makes every handshake fail.
         */
        fun fromPrivateScalar(scalar: ByteArray, publicKey: ByteArray): SoftwareKeyAgreement {
            require(scalar.size == 32) { "P-256 private scalar must be 32 bytes" }
            val s = BigInteger(1, scalar)
            require(s.signum() > 0 && s < P256.params.order) { "private scalar out of range" }
            val private = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(s, P256.params))
            return SoftwareKeyAgreement(private, P256.decodePublicKey(publicKey))
        }
    }
}
