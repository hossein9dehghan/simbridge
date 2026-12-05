package dev.simbridge.link.store

import dev.simbridge.protocol.crypto.StaticKeyAgreement
import java.io.File
import java.security.SecureRandom

/** Where the static key lives. [load] throws on errors; it returns null only if the key certainly does not exist. */
interface StaticKeyProvider {
    fun load(): StaticKeyAgreement?
    fun create(): StaticKeyAgreement
}

/** This phone's `s_R` and `device_id`. */
class Identity private constructor(val staticKey: StaticKeyAgreement, deviceId: ByteArray) {
    private val id = deviceId.copyOf()
    val deviceId: ByteArray get() = id.copyOf()

    companion object {
        private const val HEADER = "simbridge-identity-1"

        /**
         * Loads the identity, creating it on first use. Pairings belong to one static key: if the key is gone or is
         * not the one the identity was created with, all pairings are dropped and a new device id is drawn.
         * A key that exists but cannot be read right now is an error, never a reason to start over.
         */
        fun load(file: File, keys: StaticKeyProvider, paired: PairedKeyFile, random: SecureRandom = SecureRandom()): Identity {
            val store = AtomicTextFile(file)
            val existing = keys.load()
            val lines = store.read()
            if (existing != null && lines?.size == 3 && lines[0] == HEADER && lines[1] == base64Url(existing.publicKey)) {
                val id = fromBase64Url(lines[2])
                if (id?.size == 16) return Identity(existing, id)
            }
            paired.clear()
            val key = existing ?: keys.create()
            val id = ByteArray(16).also(random::nextBytes)
            store.write(listOf(HEADER, base64Url(key.publicKey), base64Url(id)))
            return Identity(key, id)
        }
    }
}
