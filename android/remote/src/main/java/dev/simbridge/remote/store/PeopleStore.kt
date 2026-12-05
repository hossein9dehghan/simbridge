package dev.simbridge.remote.store

import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.protocol.v1.Contact as ContactMessage
import dev.simbridge.protocol.v1.EmailAddress
import dev.simbridge.protocol.v1.PhoneNumber
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/** The call log of the phone (sync.md). */
class CallStore(private val db: PhoneDb) {
    private val seal get() = db.seal

    /** [newMissed]: missed calls that were not here before and are new to the user. */
    class Result(val changed: Boolean, val newMissed: List<CallRow>)

    private class Stored(val row: CallRow, val phoneId: Long, val removed: Boolean)

    private fun Sql.calls(where: String, vararg args: Any?): List<Stored> =
        query("SELECT id, address, date, duration, kind, sub, is_new, phone_id, removed FROM calls WHERE $where", *args) {
            Stored(CallRow(it.long(0), seal.openText(it.blob(1)), it.long(2), it.int(3), CallKind.entries[it.int(4)], it.int(5), it.flag(6)), it.long(7), it.flag(8))
        }

    /** Repeats are known by id and date, and change nothing but what Android corrected. [newSinceMs]: missed calls after it are new; null for history. */
    fun add(calls: List<PhoneCall>, newSinceMs: Long?): Result = db.write(Table.CALLS) { sql ->
        var changed = false
        val missed = ArrayList<CallRow>()
        for (call in calls) {
            val known = sql.calls("phone_id = ? AND date = ? LIMIT 1", call.id, call.dateMs).firstOrNull()
            if (known != null) {
                val row = known.row
                if (known.removed || (row.durationS == call.durationS && row.kind == call.kind && row.address == call.address)) continue
                sql.exec(
                    "UPDATE calls SET duration = ?, kind = ?, address = ?, is_new = ? WHERE id = ?", call.durationS, call.kind.ordinal, seal.sealText(call.address),
                    row.isNew && call.kind == CallKind.MISSED, row.id,
                )
                changed = true
                continue
            }
            val isNew = call.kind == CallKind.MISSED && newSinceMs != null && call.dateMs > newSinceMs
            val id = sql.insert(
                "INSERT INTO calls (phone_id, date, address, duration, kind, sub, is_new) VALUES (?, ?, ?, ?, ?, ?, ?)", call.id, call.dateMs, seal.sealText(call.address), call.durationS,
                call.kind.ordinal, call.subscription, isNew,
            )
            changed = true
            if (isNew) missed += CallRow(id, call.address, call.dateMs, call.durationS, call.kind, call.subscription, true)
        }
        Result(changed, missed)
    }

    /** Null: there is none, so this is the first sync. Removed ones count too. */
    fun newestMs(): Long? = db.read { sql -> sql.query("SELECT date FROM calls ORDER BY date DESC LIMIT 1") { it.long(0) }.firstOrNull() }

    /** The newest first. Blocked ones are not shown. */
    fun list(limit: Int = 1000): List<CallRow> = db.read { sql -> sql.calls("removed = 0 AND kind <> ${CallKind.BLOCKED.ordinal} ORDER BY date DESC, phone_id DESC LIMIT ?", limit).map { it.row } }

    fun watch(limit: Int = 1000): Flow<List<CallRow>> = db.watch(Table.CALLS) { list(limit) }

    fun newMissedCount(): Int = db.read { sql -> sql.query("SELECT count(*) FROM calls WHERE is_new = 1 AND removed = 0") { it.int(0) }.single() }

    fun watchNewMissed(): Flow<Int> = db.watch(Table.CALLS) { newMissedCount() }

    /** The user looks at the list. True if something changed. Null: all of them. */
    fun markSeen(ids: List<Long>? = null): Boolean = db.write(Table.CALLS) { sql ->
        if (ids != null) {
            if (ids.isNotEmpty()) sql.exec("UPDATE calls SET is_new = 0 WHERE id IN ${ids.sqlList()}")
            return@write ids.isNotEmpty()
        }
        val any = sql.query("SELECT 1 FROM calls WHERE is_new = 1 LIMIT 1") { 1 }.isNotEmpty()
        if (any) sql.exec("UPDATE calls SET is_new = 0")
        any
    }

    /** Off the list here. The row stays without its number, so that the phone's copy does not bring it back. */
    fun remove(ids: List<Long>) = db.write(Table.CALLS) { sql ->
        if (ids.isNotEmpty()) sql.exec("UPDATE calls SET removed = 1, is_new = 0, address = ? WHERE id IN ${ids.sqlList()}", ByteArray(0))
    }

    fun knownRows(): List<KnownRow> = db.read { sql ->
        sql.calls("removed = 0 AND phone_id > 0").map { KnownRow(it.row.id, RowId(it.phoneId, it.row.dateMs, it.row.address)) }.sortedWith(compareBy({ it.ref.id }, { it.ref.dateMs }))
    }

    /** What has to be asked of the phone to delete these, and what it never had. */
    fun deletions(ids: List<Long>): Pair<List<RowDeletion>, List<Long>> = if (ids.isEmpty()) emptyList<RowDeletion>() to emptyList() else db.read { sql ->
        val (there, here) = sql.calls("removed = 0 AND id IN ${ids.sqlList()}").partition { it.phoneId > 0 }
        MessageStore.deletionsOf(RowKind.CALL, there.map { KnownRow(it.row.id, RowId(it.phoneId, it.row.dateMs, it.row.address)) }) to here.map { it.row.id }
    }

    /** The whole log, up to the newest that is here. */
    fun deletionOfAll(): Pair<List<RowDeletion>, List<Long>> = db.read { sql ->
        val (known, here) = sql.calls("removed = 0").partition { it.phoneId > 0 }
        val newest = known.maxWithOrNull(compareBy({ it.row.dateMs }, { it.phoneId })) ?: return@read emptyList<RowDeletion>() to here.map { it.row.id }
        listOf(
            RowDeletion(UUID.randomUUID().toString(), RowKind.CALL, listOf(RowId(newest.phoneId, newest.row.dateMs, newest.row.address)), andOlder = true, locals = known.map { it.row.id }),
        ) to here.map { it.row.id }
    }

    fun withPhoneIds(ids: List<Long>, phoneIds: Set<Long>): Set<Long> = if (ids.isEmpty() || phoneIds.isEmpty()) emptySet() else db.read { sql ->
        sql.calls("id IN ${ids.sqlList()}").filter { it.phoneId in phoneIds }.map { it.row.id }.toSet()
    }

    /** As a backup has them: the phone's id, and the row. */
    fun saved(): List<Pair<Long, CallRow>> = db.read { sql -> sql.calls("removed = 0 ORDER BY date, id").map { it.phoneId to it.row } }

    /** The pairing is over: calls and contacts of that phone's people go, whatever happens to the messages. */
    fun erase() = db.write(Table.CALLS) { it.exec("DELETE FROM calls") }
}

/** The contacts of the phone (sync.md). */
class ContactStore(private val db: PhoneDb) {
    private val seal get() = db.seal

    fun progress(): ContactProgress = db.value(PROGRESS)?.let {
        unpack(it) { ContactProgress(readText(), readInt(), readBoolean(), if (readBoolean()) readLong() else null) }
    } ?: ContactProgress()

    fun setProgress(p: ContactProgress) = db.setValue(
        PROGRESS,
        pack {
            writeText(p.token)
            writeInt(p.generation)
            writeBoolean(p.full)
            writeBoolean(p.finishedAtMs != null)
            p.finishedAtMs?.let { writeLong(it) }
        },
    )

    /** A page and, with it, how far the sync is: never one without the other. [dropsOthers]: the last page of a full sync, what was not in it is gone. */
    fun apply(page: List<ContactMessage>, progress: ContactProgress, dropsOthers: Boolean) = db.write(Table.CONTACTS) { sql ->
        for (contact in page) {
            if (contact.lookupKey.isEmpty()) continue
            val lookup = seal.tag(contact.lookupKey)
            val clean = clean(contact)
            if (contact.deleted || clean.numbersCount == 0) {
                sql.exec("DELETE FROM contacts WHERE lookup = ?", lookup)
                sql.exec("DELETE FROM photos WHERE lookup = ?", lookup)
                continue
            }
            sql.exec("INSERT OR REPLACE INTO contacts (lookup, data, starred, generation) VALUES (?, ?, ?, ?)", lookup, seal.seal(clean.toByteArray()), clean.starred, progress.generation)
            val photo = contact.thumbnailJpeg
            if (photo.isEmpty || photo.size() > LARGEST_PHOTO) sql.exec("DELETE FROM photos WHERE lookup = ?", lookup)
            else sql.exec("INSERT OR REPLACE INTO photos (lookup, jpeg) VALUES (?, ?)", lookup, seal.seal(photo.toByteArray()))
        }
        if (dropsOthers) {
            sql.exec("DELETE FROM photos WHERE lookup IN (SELECT lookup FROM contacts WHERE generation <> ?)", progress.generation)
            sql.exec("DELETE FROM contacts WHERE generation <> ?", progress.generation)
        }
        setProgress(progress)
    }

    /** Within the limits of sync.md, whatever came. */
    private fun clean(c: ContactMessage): ContactMessage {
        val numbers = c.numbersList.take(40).filter { it.number.isNotEmpty() }.map {
            PhoneNumber.newBuilder().setNumber(it.number.take(64)).setNormalized(it.normalized.take(64)).setLabel(it.label.take(64)).setId(maxOf(0, it.id)).setKind(it.kind.take(16)).build()
        }
        val emails = c.emailsList.take(20).filter { it.address.isNotEmpty() }.map {
            EmailAddress.newBuilder().setAddress(it.address.take(200)).setLabel(it.label.take(64)).setId(maxOf(0, it.id)).setKind(it.kind.take(16)).build()
        }
        val name = c.displayName.trim().take(200)
        return ContactMessage.newBuilder().setLookupKey(c.lookupKey).setDisplayName(name.ifEmpty { numbers.firstOrNull()?.number.orEmpty() }).addAllNumbers(numbers).addAllEmails(emails)
            .setStarred(c.starred).setVersion(c.version.take(100)).build()
    }

    fun list(): List<Contact> = db.read { sql ->
        val photos = sql.query("SELECT lookup FROM photos") { it.text(0) }.toSet()
        sql.query("SELECT lookup, data FROM contacts") { it.text(0) to it.blob(1) }.mapNotNull { (lookup, data) ->
            val c = seal.open(data)?.let { ContactMessage.parseFrom(it) } ?: return@mapNotNull null
            Contact(
                c.lookupKey, c.displayName, c.numbersList.map { ContactNumber(it.number, it.normalized, it.label, it.id, it.kind) },
                c.emailsList.map { ContactEmail(it.address, it.label, it.id, it.kind) }, c.starred, c.version, lookup in photos,
            )
        }.sortedBy { it.name.lowercase() }
    }

    fun watch(): Flow<List<Contact>> = db.watch(Table.CONTACTS) { list() }

    /** JPEG, at most 96 px; null: none. */
    fun photo(key: String): ByteArray? = db.read { sql -> sql.query("SELECT jpeg FROM photos WHERE lookup = ?", seal.tag(key)) { it.blob(0) }.firstOrNull()?.let(seal::open) }

    fun erase() = db.write(Table.CONTACTS) {
        it.exec("DELETE FROM contacts")
        it.exec("DELETE FROM photos")
        db.removeValue(PROGRESS)
    }

    companion object {
        private const val PROGRESS = "contacts"
        private const val LARGEST_PHOTO = 8 * 1024
    }
}

/** Whose name is shown for a number: the rule of sync.md. Made of one list, and asked often. */
class Directory(val contacts: List<Contact>) {
    private val byKey = contacts.associateBy { it.key }
    private val numbers = contacts.flatMap { c -> c.numbers.map { ContactMatch.Number(c.key, it.normalized.ifEmpty { plain(it.number) }) } }
    private val found = HashMap<String, Contact?>()

    private fun plain(number: String) = Addresses.cleaned(number).filterIndexed { i, c -> c in '0'..'9' || (c == '+' && i == 0) }

    @Synchronized
    fun of(address: String): Contact? = found.getOrPut(address) { ContactMatch.find(address, numbers)?.let(byKey::get) }

    fun contact(key: String): Contact? = byKey[key]
}
