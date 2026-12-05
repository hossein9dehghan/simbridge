package dev.simbridge.server

import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/** The one name and password with which the app may pair again, for a moment. Never logged. */
internal class RenewTicket(val name: String, val password: String) {
    override fun toString() = "ticket"
}

/**
 * Lets the app pair its own key with this phone's Wireless debugging once more, so that Android counts its 7 days anew. In the shell
 * process; the app asks for it only if its user switched that on. Nothing is renewed that Android does not know (any more): what the user
 * removed, or Android forgot, stays away. Wireless debugging is never switched on for it, and no question of Android is answered.
 *
 * Android has one pairing at a time for everybody, and beginning a second one while a person's dialog waits can break the first. So only
 * while the screen is off, and closed again at once. No Android classes here.
 */
internal class RenewEngine(
    private val world: World,
    /** Runs an action later, on any thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val random: () -> String = ::randomWord,
) {
    interface World {
        fun wireless(): Boolean
        fun screenOn(): Boolean

        /** The public keys that Android lets in without a question, as it prints them, each with the time that it counts from. Null: it does not say. Null as a time: not readable (Samsung's Android 17 prints none). */
        fun known(): Map<String, Long?>?

        fun open(name: String, password: String)
        fun close()
    }

    private var round = 0
    private var open = false
    private val opened = ArrayDeque<Long>()
    private var doneMs: Long? = null

    /** [key]: the app's public key in adb's form, without its name. Throws with one of the words below. */
    @Synchronized
    fun open(key: String): RenewTicket {
        val now = nowMs()
        while (opened.isNotEmpty() && now - opened.first() >= DAY_MS) opened.removeFirst()
        if (!KEY.matches(key)) throw IOException(UNKNOWN)
        if (open || opened.size >= TRIES || doneMs.let { it != null && now - it < PERIOD_MS }) throw IOException(TOO_SOON)
        if (!world.wireless()) throw IOException(OFF)
        if (world.screenOn()) throw IOException(IN_USE)
        val known = world.known() ?: throw IOException(UNREADABLE)
        if (key !in known) throw IOException(UNKNOWN)
        // A key that is listed but whose age cannot be read: the app has asked by its own date of the pairing (KeyRenewal), and that counts.
        // Never the other way round: a date of ours says nothing about a key that is not listed.
        known[key]?.let { if (wallMs() - it in 0 until YOUNG_MS) throw IOException(TOO_SOON) }
        opened.addLast(now)
        val ticket = RenewTicket(PREFIX + random().take(12), random())
        open = true
        val mine = ++round
        later(LIMIT_MS) { closeRound(mine) }
        try {
            world.open(ticket.name, ticket.password)
        } catch (e: Exception) {
            shut()
            throw IOException(REFUSED)
        }
        return ticket
    }

    /** [paired]: the app's side worked. */
    @Synchronized
    fun close(paired: Boolean) {
        if (paired && open) doneMs = nowMs()
        shut()
    }

    /** The app is gone, or somebody took the phone into the hand: whoever wants to pair now must be able to. */
    @Synchronized
    fun stop() = shut()

    @Synchronized
    private fun closeRound(mine: Int) {
        if (mine == round) shut()
    }

    private fun shut() {
        if (!open) return
        open = false
        runCatching { world.close() }
    }

    companion object {
        const val OFF = "wireless debugging is off"
        const val IN_USE = "the phone is in use"
        const val UNREADABLE = "android does not tell its keys"
        const val UNKNOWN = "android does not know this key"
        const val TOO_SOON = "not again so soon"
        const val REFUSED = "android did not open it"

        const val PREFIX = "simbridge-"
        const val LIMIT_MS = 25_000L
        const val TRIES = 3
        const val DAY_MS = 24 * 3_600_000L
        const val PERIOD_MS = 20 * 3_600_000L

        /** As in [KeyRenewal]: nothing to do for a key that Android counts from later than this. */
        const val YOUNG_MS = KeyRenewal.FROM_DAYS * DAY_MS
        private val KEY = Regex("[A-Za-z0-9+/]{200,1500}={0,2}")
        private const val LETTERS = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        /** About 140 bits. */
        private fun randomWord(): String = SecureRandom().let { r -> String(CharArray(24) { LETTERS[r.nextInt(LETTERS.length)] }) }
    }
}

/** What `dumpsys adb` prints, as far as we look at it. No Android classes. */
internal object AdbDump {
    /** Every adb public key begins like this: the number of words of a 2048 bit modulus. It may follow a "=": the first one of `user_keys=`, the only place where a
     * phone whose store is binary prints it. */
    private val KEY = Regex("(?<![A-Za-z0-9+/])QAAAA[A-Za-z0-9+/]{500,900}={0,2}")

    fun keys(dump: String): Set<String>? = if ("debugging_manager" in dump || "user_keys" in dump) KEY.findAll(dump).map { it.value }.toSet() else null

    fun known(dump: String): Map<String, Long?>? = keys(dump)?.associateWith { lastMs(dump, it) }

    /** When Android last counted [key] from, if it prints that as text. */
    fun lastMs(dump: String, key: String): Long? {
        val at = dump.indexOf("key=\"$key").takeIf { it >= 0 } ?: return null
        val tag = dump.substring(dump.lastIndexOf('<', at).coerceAtLeast(0), dump.indexOf('>', at).takeIf { it >= 0 } ?: dump.length)
        return Regex("lastConnection=\"(\\d{10,16})\"").find(tag)?.groupValues?.get(1)?.toLongOrNull()
    }

    /** For the probe: never the key itself. */
    fun short(key: String): String = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
}
