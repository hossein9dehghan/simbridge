package dev.simbridge.link.contacts

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import java.util.TreeMap

/**
 * What the contacts looked like at the last scan, and in which order they changed: every change of a contact, and its
 * disappearance, gets the next revision. Android itself has no such order: a merge or split leaves nothing but other
 * lookup keys, and deletions are kept for 30 days, without their lookup keys.
 *
 * Holds ids, lookup keys and times: no numbers, names or pictures. (Android builds the key of a contact that belongs to
 * no account from its name, so the file is as private as the contacts are; it is in the app's own storage, not in
 * backups, and deleted with the last pairing.)
 *
 * Not thread-safe.
 */
internal class ContactIndex private constructor(private val file: AtomicTextFile, val epoch: Long, private val maxTombstones: Int) {
    class Entry(val lookupKey: String, var id: Long, var updatedAtMs: Long, var revision: Long, var deleted: Boolean) {
        internal var seen = false
    }

    private val byKey = LinkedHashMap<String, Entry>()
    private val byRevision = TreeMap<Long, Entry>()
    private var changed = false

    /** The newest revision, 0 if there was never anything. */
    var last = 0L
        private set

    /** What is older than this may lack tombstones. */
    private var floor = 0L

    /** Whether everything after [revision] is still known. */
    fun knows(revision: Long) = revision in floor..last

    /** All contacts, for a receiver that certainly has nothing. Oldest change first. */
    fun all(): Sequence<Entry> = byRevision.values.asSequence().filterNot { it.deleted }

    /** Changes after [revision], with tombstones, oldest first. */
    fun after(revision: Long): Sequence<Entry> = byRevision.tailMap(revision, false).values.asSequence()

    /**
     * Compares with what is there now. Writes to the disk before it returns, if anything changed. If it throws, it must be
     * called again before anything else: a scan that broke off has changed nothing, a failed write is done again.
     */
    fun update(scan: (each: (ContactStamp) -> Unit) -> Unit) {
        for (e in byKey.values) e.seen = false
        val news = ArrayList<ContactStamp>()
        scan { now ->
            val known = byKey[now.lookupKey]
            if (known == null || known.deleted || known.id != now.id || known.updatedAtMs != now.updatedAtMs) news += now
            known?.seen = true
        }
        // First what is gone: a number that moved to another contact should not seem to have two.
        for (e in byKey.values) if (!e.seen && !e.deleted) {
            e.deleted = true
            touch(e)
        }
        for (now in news) {
            val e = byKey.getOrPut(now.lookupKey) { Entry(now.lookupKey, now.id, now.updatedAtMs, 0, false) }
            e.id = now.id
            e.updatedAtMs = now.updatedAtMs
            e.deleted = false
            touch(e)
        }
        dropOldTombstones()
        if (changed) save()
        changed = false
    }

    private fun touch(e: Entry) {
        byRevision.remove(e.revision)
        e.revision = ++last
        byRevision[e.revision] = e
        changed = true
    }

    private fun dropOldTombstones() {
        val tombstones = byRevision.values.filter { it.deleted }
        for (old in tombstones.dropLast(maxTombstones)) {
            byRevision.remove(old.revision)
            byKey.remove(old.lookupKey)
            floor = old.revision
        }
    }

    private fun save() = file.write(
        listOf("$HEADER $epoch $last $floor") + byRevision.values.map { e ->
            "${e.revision} ${e.id} ${e.updatedAtMs} ${if (e.deleted) 1 else 0} ${base64Url(e.lookupKey.toByteArray())}"
        },
    )

    private fun read(lines: List<String>): Boolean {
        for (line in lines) {
            val parts = line.split(' ')
            if (parts.size != 5) return false
            val numbers = parts.take(4).map { it.toLongOrNull() ?: return false }
            val key = fromBase64Url(parts[4])?.let { String(it) } ?: return false
            val e = Entry(key, numbers[1], numbers[2], numbers[0], numbers[3] == 1L)
            if (e.revision !in 1..last || byRevision.put(e.revision, e) != null || byKey.put(key, e) != null) return false
        }
        return true
    }

    companion object {
        private const val HEADER = "simbridge-contacts-1"
        const val MAX_TOMBSTONES = 2_000

        /** The one in [file], or a new one if there is none or it is damaged: then all iPhones start over. */
        fun load(file: AtomicTextFile, newEpoch: () -> Long, maxTombstones: Int = MAX_TOMBSTONES): ContactIndex {
            val lines = file.read()
            val head = lines?.firstOrNull()?.split(' ')
            val numbers = head?.drop(1)?.mapNotNull { it.toLongOrNull() }
            if (lines != null && head?.firstOrNull() == HEADER && head.size == 4 && numbers?.size == 3) {
                val index = ContactIndex(file, numbers[0], maxTombstones)
                index.last = numbers[1]
                index.floor = numbers[2]
                if (index.read(lines.drop(1))) return index
            }
            return ContactIndex(file, newEpoch(), maxTombstones).also { it.changed = true } // the epoch must be on disk before it is used
        }
    }
}
