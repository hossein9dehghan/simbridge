package dev.simbridge.link.key

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.StaticKeyProvider
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import dev.simbridge.protocol.crypto.P256
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where `s_R` is: in Android Keystore, which can do ECDH since Android 12. Before that a software key that Keystore encrypts ([WrappedKeyProvider]); it stays that
 * one when the phone gets a newer Android, because the pairings belong to it.
 */
class StaticKeys(private val file: AtomicTextFile, private val alias: String = KeystoreKeyProvider.ALIAS, sealAlias: String = KeystoreSeal.ALIAS) : StaticKeyProvider {
    private val keystore = KeystoreKeyProvider(alias)
    private val wrapped = WrappedKeyProvider(file, KeystoreSeal(sealAlias))

    override fun load(): StaticKeyAgreement? = keystore.load() ?: wrapped.load()
    override fun create(): StaticKeyAgreement = if (Build.VERSION.SDK_INT >= 31) keystore.create() else wrapped.create()

    /** The key that encrypts stays: others may be encrypted by it. */
    fun delete() {
        keystore.delete()
        file.delete()
    }
}

/** Encrypts with a key that does not leave its place. */
interface Seal {
    fun seal(plain: ByteArray): ByteArray

    /** Null: it can never be opened again, because its key is gone. Any other failure throws, and may be temporary. */
    fun open(sealed: ByteArray): ByteArray?
}

/** A P-256 key in memory, and in [file] encrypted by [seal]. */
class WrappedKeyProvider(private val file: AtomicTextFile, private val seal: Seal) : StaticKeyProvider {
    override fun load(): StaticKeyAgreement? {
        val lines = file.read() ?: return null
        if (lines.size != 3 || lines[0] != HEADER) return null
        val publicKey = fromBase64Url(lines[1]) ?: return null
        val sealed = fromBase64Url(lines[2]) ?: return null
        val pkcs8 = seal.open(sealed) ?: return null
        try {
            return SoftwareKeyAgreement(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8)), P256.decodePublicKey(publicKey))
        } finally {
            pkcs8.fill(0)
        }
    }

    override fun create(): StaticKeyAgreement {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pkcs8 = pair.private.encoded
        try {
            val key = SoftwareKeyAgreement(pair.private, pair.public as ECPublicKey)
            file.write(listOf(HEADER, base64Url(key.publicKey), base64Url(seal.seal(pkcs8))))
            return key
        } finally {
            pkcs8.fill(0)
        }
    }

    private companion object {
        const val HEADER = "simbridge-static-key-1"
    }
}

/** AES-256-GCM with a key of Android Keystore. Usable while the phone is locked, as [KeystoreKeyProvider]. */
class KeystoreSeal(private val alias: String = ALIAS) : Seal {
    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key() ?: newKey())
        return cipher.iv.also { check(it.size == IV_BYTES) } + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray? {
        val key = key()
        if (key == null || sealed.size <= IV_BYTES) return null
        return try {
            Cipher.getInstance(CIPHER).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV_BYTES))
                doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
            }
        } catch (_: AEADBadTagException) {
            null
        } catch (_: KeyPermanentlyInvalidatedException) {
            null
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("static key is not readable", e)
        }
    }

    private fun key(): SecretKey? {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (!store.containsAlias(alias)) return null
        return store.getKey(alias, null) as? SecretKey ?: error("the key of the static key is not readable")
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
        )
        generateKey()
    }

    companion object {
        const val ALIAS = "simbridge-static-wrap-v1"
        private const val PROVIDER = "AndroidKeyStore"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
    }
}
