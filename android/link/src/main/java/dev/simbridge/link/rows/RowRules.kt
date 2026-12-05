package dev.simbridge.link.rows

import dev.simbridge.link.call.PhoneNumbers
import dev.simbridge.link.store.AtomicTextFile
import kotlin.math.abs

/** What makes two rows the same one (`rows.md`). */
internal object RowRules {
    private const val MOVED_MS = 10 * 60_000L

    /** Messaging apps may date a message again when it was sent. */
    fun same(row: Row, id: Long, dateMs: Long): Boolean =
        row.id == id && (row.dateMs == dateMs || (!row.received && abs(row.dateMs - dateMs) <= MOVED_MS))

    /** Words are senders, compared as they are; of numbers the last digits, because the country code may be missing. */
    fun sameAddress(a: String, b: String): Boolean =
        a.trim().equals(b.trim(), ignoreCase = true) || (a.none(Char::isLetter) && b.none(Char::isLetter) && PhoneNumbers.same(a, b))
}

/** Made of ids and dates in any order. Says only whether two sets of rows are the same. */
internal class RowStamp {
    private var sum = 0L
    var rows = 0
        private set

    fun add(id: Long, dateMs: Long) {
        sum += mix(mix(id) xor dateMs)
        rows++
    }

    /** Never 0, which stands for "none". */
    val value: Long get() = mix(sum + rows).let { if (it == 0L) 1 else it }

    /** The finalizer of SplitMix64. */
    private fun mix(x: Long): Long {
        var z = x + -0x61c8864680b583ebL
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }
}

/** The wishes of the iPhones that were begun: only their ids, the newest [remembered] of each. Not thread-safe. */
internal class WishMemory(private val file: AtomicTextFile, private val remembered: Int = 500) {
    private var loaded: LinkedHashSet<String>? = null

    private fun all(): LinkedHashSet<String> = loaded ?: LinkedHashSet(file.read().orEmpty()).also { loaded = it }

    fun knows(peer: String, id: String) = "$peer $id" in all()

    /** On the disk when it returns. */
    fun add(peer: String, id: String) {
        val next = LinkedHashSet(all())
        if (!next.add("$peer $id")) return
        val mine = next.filter { it.startsWith("$peer ") }
        mine.take(maxOf(0, mine.size - remembered)).forEach(next::remove)
        write(next)
    }

    fun forget(peer: String) {
        val next = LinkedHashSet(all())
        if (next.removeAll { it.startsWith("$peer ") }) write(next)
    }

    private fun write(next: LinkedHashSet<String>) {
        file.write(next.toList())
        loaded = next // only what is on disk
    }
}
