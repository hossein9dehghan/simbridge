package dev.simbridge.link.store

import dev.simbridge.protocol.crypto.P256
import dev.simbridge.protocol.link.PairedKeys
import java.io.File

/** A paired iPhone. */
class PairedPhone(staticKey: ByteArray, val pairedAtMs: Long) {
    private val key = staticKey.copyOf()
    val staticKey: ByteArray get() = key.copyOf()

    /** Stable, not secret; the key in [dev.simbridge.link.LinkState.connections]. */
    val id: String = peerTag(key)
    override fun toString() = "PairedPhone(redacted)"
}

/**
 * The paired phones' public keys in app-private storage. Fails closed: an unreadable or damaged file means that
 * nobody is paired. [add] returns only after the file is on disk.
 */
class PairedKeyFile(file: File, private val wallClockMs: () -> Long = System::currentTimeMillis) : PairedKeys {
    private val file = AtomicTextFile(file)
    private val phones = LinkedHashMap<String, Long>()

    init {
        val lines = try {
            this.file.read()
        } catch (_: java.io.IOException) {
            null
        }
        if (lines != null && lines.firstOrNull() == HEADER) {
            val parsed = lines.drop(1).map(::parse)
            if (parsed.all { it != null }) parsed.forEach { phones[it!!.first] = it.second }
        }
    }

    private fun parse(line: String): Pair<String, Long>? {
        val parts = line.split(' ')
        if (parts.size != 2) return null
        val key = fromBase64Url(parts[0]) ?: return null
        val at = parts[1].toLongOrNull() ?: return null
        return if (P256.isValidPublicKey(key)) parts[0] to at else null
    }

    @Synchronized
    override fun isPaired(initiatorStatic: ByteArray): Boolean = base64Url(initiatorStatic) in phones

    @Synchronized
    override fun add(initiatorStatic: ByteArray) {
        require(P256.isValidPublicKey(initiatorStatic))
        change { it[base64Url(initiatorStatic)] = wallClockMs() }
    }

    @Synchronized
    override fun remove(initiatorStatic: ByteArray) {
        val key = base64Url(initiatorStatic)
        // Forget it in memory first: even if the disk fails, it is unpaired until the next start.
        if (phones.remove(key) != null) save(phones)
    }

    @Synchronized
    fun clear() {
        phones.clear()
        file.delete()
    }

    @Synchronized
    fun list(): List<PairedPhone> = phones.map { (key, at) -> PairedPhone(checkNotNull(fromBase64Url(key)), at) }

    private fun change(edit: (MutableMap<String, Long>) -> Unit) {
        val next = LinkedHashMap(phones).also(edit)
        save(next)
        phones.clear()
        phones.putAll(next)
    }

    private fun save(content: Map<String, Long>) = file.write(listOf(HEADER) + content.map { (k, at) -> "$k $at" })

    private companion object {
        const val HEADER = "simbridge-paired-1"
    }
}
