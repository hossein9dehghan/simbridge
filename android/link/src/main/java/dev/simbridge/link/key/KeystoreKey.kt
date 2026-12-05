package dev.simbridge.link.key

import android.annotation.SuppressLint
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.simbridge.link.store.StaticKeyProvider
import dev.simbridge.protocol.crypto.P256
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

private const val PROVIDER = "AndroidKeyStore"

/** `s_R`: a P-256 key that never leaves Android Keystore and can only do ECDH. */
internal class KeystoreKeyAgreement(private val privateKey: PrivateKey, publicKey: ECPublicKey) : StaticKeyAgreement {
    private val encoded = P256.encodePublicKey(publicKey)

    override val publicKey: ByteArray get() = encoded.copyOf()

    override fun agree(peerPublic: ByteArray): ByteArray {
        val peer = P256.decodePublicKey(peerPublic) // checks that the point is on the curve
        val agreement = KeyAgreement.getInstance("ECDH", PROVIDER)
        agreement.init(privateKey)
        agreement.doPhase(peer, true)
        val secret = agreement.generateSecret()
        check(secret.size == P256.SHARED_SECRET_SIZE) { "unexpected ECDH output length" }
        return secret
    }
}

/** Keeps the key usable while the phone is locked: the link must work without the user. */
class KeystoreKeyProvider(private val alias: String = ALIAS) : StaticKeyProvider {
    override fun load(): StaticKeyAgreement? {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (!store.containsAlias(alias)) return null
        val key = store.getKey(alias, null) as? PrivateKey ?: error("static key is not readable")
        val certificate = store.getCertificate(alias) ?: error("static key has no certificate")
        return KeystoreKeyAgreement(key, certificate.publicKey as ECPublicKey)
    }

    @SuppressLint("InlinedApi") // Android 12 and later only, see StaticKeys
    override fun create(): StaticKeyAgreement {
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .build(),
        )
        val pair = generator.generateKeyPair()
        return KeystoreKeyAgreement(pair.private, pair.public as ECPublicKey)
    }

    fun delete() = KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(alias)

    companion object {
        const val ALIAS = "simbridge-static-v1"
    }
}
