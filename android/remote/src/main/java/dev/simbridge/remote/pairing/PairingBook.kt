package dev.simbridge.remote.pairing

import dev.simbridge.link.key.StaticKeys
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.crypto.P256
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import java.io.File
import java.io.IOException

/** A phone with a SIM that this one is paired with, or is being paired with. */
class SimPhone(
    responderStatic: ByteArray,
    deviceId: ByteArray,
    /** Names this phone's own key for it. */
    val keyId: String,
    /** False until the phone showed that it has stored our key. */
    val confirmed: Boolean,
    val pairedAtMs: Long,
    /** Under which Bluetooth address it was met last. It changes, so this may be old. */
    val hint: String? = null,
    /** What the phone calls its model; empty until it has said so. */
    val name: String = "",
) {
    private val key = responderStatic.copyOf()
    private val device = deviceId.copyOf()
    val responderStatic: ByteArray get() = key.copyOf()
    val deviceId: ByteArray get() = device.copyOf()

    /** Stable, and not secret. */
    val id: String = peerTag(key + device)

    fun with(confirmed: Boolean = this.confirmed, hint: String? = this.hint, name: String = this.name) =
        SimPhone(key, device, keyId, confirmed, pairedAtMs, hint, name)

    override fun equals(other: Any?) =
        other is SimPhone && other.id == id && other.keyId == keyId && other.confirmed == confirmed && other.hint == hint && other.name == name

    override fun hashCode() = id.hashCode()
    override fun toString() = "SimPhone(redacted)"
}

/**
 * The paired phones, of which one is used at a time. Fails closed: an unreadable or damaged file means that there are none, and then nothing
 * is written over it until something is paired. Every change is on disk when its method returns, or throws [IOException].
 */
class PairingBook(private val file: AtomicTextFile) {
    private val phones = LinkedHashMap<String, SimPhone>()
    private var currentId: String? = null

    init {
        val lines = try {
            file.read()
        } catch (_: IOException) {
            null
        }
        if (lines != null && lines.firstOrNull() == HEADER) {
            val parsed = lines.drop(2).map(::parse)
            if (parsed.all { it != null }) {
                // One that was interrupted: the phone never showed that it knows us.
                parsed.filterNotNull().filter { it.confirmed }.forEach { phones[it.id] = it }
                currentId = lines.getOrNull(1)?.takeIf { it in phones } ?: phones.keys.firstOrNull()
            }
        }
    }

    @Synchronized
    fun list(): List<SimPhone> = phones.values.toList()

    /** The one that is used. */
    @get:Synchronized
    val current: SimPhone? get() = currentId?.let(phones::get)

    @Synchronized
    fun get(id: String): SimPhone? = phones[id]

    @Synchronized
    fun put(phone: SimPhone, use: Boolean) = change {
        phones[phone.id] = phone
        if (use) currentId = phone.id
    }

    @Synchronized
    fun use(id: String) {
        if (id in phones && id != currentId) change { currentId = id }
    }

    @Synchronized
    fun remove(id: String) {
        if (id !in phones) return
        // In memory first: even if the disk fails, it is gone until the next start.
        phones.remove(id)
        if (currentId == id) currentId = phones.keys.firstOrNull()
        save()
    }

    private fun change(edit: () -> Unit) {
        val before = LinkedHashMap(phones)
        val wasCurrent = currentId
        edit()
        try {
            save()
        } catch (e: IOException) {
            phones.clear()
            phones.putAll(before)
            currentId = wasCurrent
            throw e
        }
    }

    private fun save() = file.write(listOf(HEADER, currentId ?: "-") + phones.values.map(::line))

    private fun line(p: SimPhone) = listOf(
        base64Url(p.responderStatic), base64Url(p.deviceId), p.keyId, if (p.confirmed) "1" else "0", p.pairedAtMs.toString(), p.hint ?: "-",
        if (p.name.isEmpty()) "-" else base64Url(p.name.toByteArray()),
    ).joinToString(" ")

    private fun parse(line: String): SimPhone? {
        val f = line.split(' ')
        if (f.size != 7) return null
        val key = fromBase64Url(f[0])?.takeIf(P256::isValidPublicKey) ?: return null
        val device = fromBase64Url(f[1])?.takeIf { it.size == 16 } ?: return null
        val at = f[4].toLongOrNull() ?: return null
        val name = if (f[6] == "-") "" else fromBase64Url(f[6])?.toString(Charsets.UTF_8) ?: return null
        return SimPhone(key, device, f[2], f[3] == "1", at, f[5].takeIf { it != "-" }, name)
    }

    private companion object {
        const val HEADER = "simbridge-sim-phones-1"
    }
}

/** This phone's own keys, a new one for each pairing: two SIM phones cannot tell that they know the same second phone. */
interface OwnKeys {
    /** Throws if it cannot be made. */
    fun create(keyId: String): StaticKeyAgreement

    /** Null: it certainly does not exist. Throws if it cannot be read now. */
    fun load(keyId: String): StaticKeyAgreement?
    fun delete(keyId: String)
}

/** In Android Keystore, and before Android 12 encrypted by a key of it ([StaticKeys]). */
class KeystoreKeys(private val directory: File) : OwnKeys {
    private fun keys(keyId: String) = StaticKeys(AtomicTextFile(File(directory, "key-$keyId")), PREFIX + keyId, SEAL)

    override fun create(keyId: String): StaticKeyAgreement = keys(keyId).create()
    override fun load(keyId: String): StaticKeyAgreement? = keys(keyId).load()
    override fun delete(keyId: String) = keys(keyId).delete()

    companion object {
        const val PREFIX = "simbridge-remote-"
        const val SEAL = "simbridge-remote-wrap-v1"
    }
}

/** Why pairing did not work. */
enum class PairingProblem {
    /** Another app's code, or a damaged one. */
    NOT_A_CODE,

    /** The code needs a newer SimBridge on this phone. */
    NEWER_APP,
    EXPIRED,
    BLUETOOTH_OFF,
    BLUETOOTH_NOT_ALLOWED,

    /** The phone did not answer, or refused. */
    NO_ANSWER,

    /** The key could not be made or stored. */
    THIS_PHONE,
    CANCELLED,

    /** Another pairing is running, or the link is off. */
    BUSY,
}

/** Decides what to do with each code that the camera sees: it reports the same one many times a second. */
class ScannedCodes {
    sealed interface Verdict {
        /** Try to pair with it. */
        class Pair(val code: String) : Verdict

        /** Some other QR code: say so. */
        data object Other : Verdict
        data object Ignore : Verdict
    }

    private var busy = false

    /** A code works once, so one that failed is not tried again. */
    private var used: String? = null

    fun scanned(code: String): Verdict {
        if (busy || code == used) return Verdict.Ignore
        if (!code.startsWith(PREFIX)) return Verdict.Other
        busy = true
        used = code
        return Verdict.Pair(code)
    }

    /** Ready for the next one, after a failure. [mayRepeat]: it did not use the code up. */
    fun reset(mayRepeat: Boolean) {
        busy = false
        if (mayRepeat) used = null
    }

    companion object {
        const val PREFIX = "simbridge://pair?"

        /** What the user typed or pasted: spaces and line breaks of a mail or a chat are none of the code's. */
        fun cleaned(text: String): String = text.filterNot { it.isWhitespace() || it == '‎' || it == '‏' || it == '​' }

        /** Whether it is a pairing code of a version that this app does not know. */
        fun isNewer(code: String): Boolean {
            if (!code.startsWith(PREFIX)) return false
            val version = code.removePrefix(PREFIX).split('&').firstOrNull { it.startsWith("v=") }?.removePrefix("v=")
            return version != null && version != "1" && version.isNotEmpty() && version.length <= 9 && version.all { it in '0'..'9' } && (version == "0" || version[0] != '0')
        }
    }
}
