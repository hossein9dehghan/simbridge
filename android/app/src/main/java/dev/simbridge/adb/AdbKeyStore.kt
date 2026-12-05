package dev.simbridge.adb

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists our [AdbKey] in noBackupFilesDir: PKCS#8 encrypted with AES-256-GCM under a
 * non-exportable Android Keystore key. The certificate is public and stored as is.
 */
internal object AdbKeyStore {
    private const val WRAP_KEY_ALIAS = "simbridge_adb_key_wrap"
    private const val GCM_IV_BYTES = 12

    @Volatile private var cached: AdbKey? = null

    /** Loads our key, creating it on first use: for pairing. Blocking. */
    @Synchronized
    fun get(context: Context): AdbKey = existing(context) ?: create(keyFile(context), certFile(context)).also { cached = it }

    /**
     * Our key if there is one, for connecting. Nothing is created or replaced, so that a Keystore that is not ready after a
     * restart cannot cost the pairing. Blocking.
     */
    @Synchronized
    fun existing(context: Context): AdbKey? {
        cached?.let { return it }
        val keyFile = keyFile(context)
        val certFile = certFile(context)
        return if (keyFile.exists() && certFile.exists()) load(keyFile, certFile)?.also { cached = it } else null
    }

    private fun directory(context: Context) = File(context.noBackupFilesDir, "adb").apply { mkdirs() }
    private fun keyFile(context: Context) = File(directory(context), "adbkey.enc")
    private fun certFile(context: Context) = File(directory(context), "adbkey.crt")

    /**
     * Null when the stored key can never be decrypted again (the Keystore key is gone or is not
     * the one that wrapped it), so a new identity has to be made and paired. Other failures
     * propagate: they may be temporary and must not throw away a paired key.
     */
    private fun load(keyFile: File, certFile: File): AdbKey? {
        val wrapKey = existingWrapKey() ?: return null
        val blob = keyFile.readBytes()
        val pkcs8 = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, wrapKey, GCMParameterSpec(128, blob, 0, GCM_IV_BYTES))
                doFinal(blob, GCM_IV_BYTES, blob.size - GCM_IV_BYTES)
            }
        } catch (e: AEADBadTagException) {
            AdbLog.e("stored adb key does not decrypt (pairing is needed again)")
            return null
        } catch (e: KeyPermanentlyInvalidatedException) {
            AdbLog.e("Keystore key invalidated (pairing is needed again)")
            return null
        }
        return try {
            AdbKey.fromEncoded(pkcs8, certFile.readBytes())
        } finally {
            pkcs8.fill(0)
        }
    }

    private fun create(keyFile: File, certFile: File): AdbKey {
        val key = AdbKey.generate()
        val pkcs8 = key.privateKeyPkcs8()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, existingWrapKey() ?: newWrapKey())
        val iv = cipher.iv
        check(iv.size == GCM_IV_BYTES)
        // Certificate first: load() needs both files, so a crash in between just starts over.
        keyFile.delete()
        writeAtomically(certFile, key.certificate.encoded)
        writeAtomically(keyFile, iv + cipher.doFinal(pkcs8))
        pkcs8.fill(0)
        return key
    }

    private fun existingWrapKey(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(WRAP_KEY_ALIAS, null) as? SecretKey

    private fun newWrapKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            WRAP_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }
            .generateKey()
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        check(tmp.renameTo(file)) { "rename ${tmp.name} failed" }
    }

    /** Name shown under Settings › Wireless debugging › Paired devices. */
    fun deviceLabel() = "SimBridge@${Build.MODEL.replace(Regex("[^A-Za-z0-9._-]"), "")}"
}
