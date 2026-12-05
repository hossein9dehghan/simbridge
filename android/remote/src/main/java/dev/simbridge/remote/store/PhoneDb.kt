package dev.simbridge.remote.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlin.coroutines.CoroutineContext

/** What changed, for those who look. */
enum class Table { MESSAGES, CALLS, CONTACTS, VALUES }

/**
 * The copy of one SIM phone's messages, calls and contacts on this phone, which is the truth of nothing but the user's wishes. What people wrote and who they
 * are is encrypted ([TextSeal]). Every change is on disk when its method returns, or it throws and leaves nothing behind. Blocking; any thread.
 */
class PhoneDb(private val sql: Sql, val seal: TextSeal, private val lookOn: CoroutineContext = Dispatchers.IO) : AutoCloseable {
    /** How often each was changed: none is ever missed, however slow somebody looks. */
    private val changes = Table.entries.associateWith { MutableStateFlow(0L) }
    private val touched = HashSet<Table>()
    private var writing = false

    init {
        val version = sql.query("PRAGMA user_version") { it.int(0) }.single()
        if (version < VERSION) sql.transaction {
            SCHEMA.forEach { sql.exec(it) }
            sql.exec("PRAGMA user_version = $VERSION")
        }
    }

    /** Looks at the database. */
    fun <T> read(body: (Sql) -> T): T = synchronized(this) { body(sql) }

    /** Changes it, all or nothing. May be called inside itself. */
    fun <T> write(vararg tables: Table, body: (Sql) -> T): T {
        val done: Set<Table>
        val result: T
        synchronized(this) {
            if (writing) {
                touched += tables
                return body(sql)
            }
            writing = true
            touched.clear()
            touched += tables
            try {
                result = sql.transaction { body(sql) }
            } finally {
                writing = false
            }
            done = touched.toSet()
        }
        done.forEach { changes.getValue(it).update { n -> n + 1 } }
        return result
    }

    /** [look] now, and after every change of one of [tables]. */
    fun <T> watch(vararg tables: Table, look: () -> T): Flow<T> =
        tables.map(changes::getValue).merge().conflate().map { look() }.distinctUntilChanged().flowOn(lookOn)

    // ------------------------------------------------------------ small values

    fun value(name: String): ByteArray? = read { it.query("SELECT data FROM vals WHERE name = ?", name) { r -> r.blob(0) } }.firstOrNull()?.let(seal::open)

    fun setValue(name: String, data: ByteArray) {
        write(Table.VALUES) { it.exec("INSERT OR REPLACE INTO vals (name, data) VALUES (?, ?)", name, seal.seal(data)) }
    }

    fun removeValue(name: String) {
        write(Table.VALUES) { it.exec("DELETE FROM vals WHERE name = ?", name) }
    }

    fun number(name: String): Long? = value(name)?.toString(Charsets.UTF_8)?.toLongOrNull()
    fun setNumber(name: String, value: Long) = setValue(name, value.toString().toByteArray())

    /** The key of the texts still is the one that the database was made with. */
    fun isReadable(): Boolean = read { it.query("SELECT data FROM vals WHERE name = ?", PROBE) { r -> r.blob(0) } }.firstOrNull()
        .let { if (it == null) true.also { setValue(PROBE, byteArrayOf(1)) } else seal.open(it) != null }

    fun eraseAll() = write(*Table.entries.toTypedArray()) { sql -> TABLES.forEach { sql.exec("DELETE FROM $it") } }

    override fun close() = synchronized(this) { sql.close() }

    private companion object {
        const val VERSION = 1
        const val PROBE = "probe"
        val TABLES = listOf("threads", "messages", "mms", "calls", "contacts", "photos", "vals")

        /** BLOB columns of text are encrypted, `key` and `lookup` of threads and contacts are tags. */
        val SCHEMA = listOf(
            """CREATE TABLE threads (
                id INTEGER PRIMARY KEY AUTOINCREMENT, address BLOB NOT NULL, key TEXT NOT NULL, phone_thread INTEGER NOT NULL DEFAULT 0, grouped INTEGER NOT NULL DEFAULT 0,
                members BLOB NOT NULL, has_messages INTEGER NOT NULL DEFAULT 0, last_date INTEGER NOT NULL DEFAULT 0, last_text BLOB NOT NULL, last_outgoing INTEGER NOT NULL DEFAULT 0,
                last_status INTEGER NOT NULL DEFAULT 2, last_sub INTEGER NOT NULL DEFAULT 0, last_message INTEGER NOT NULL DEFAULT 0, unread INTEGER NOT NULL DEFAULT 0,
                pinned INTEGER NOT NULL DEFAULT 0, muted INTEGER NOT NULL DEFAULT 0, complete INTEGER NOT NULL DEFAULT 0, removed_through INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX threads_key ON threads (key)",
            "CREATE INDEX threads_date ON threads (last_date)",
            """CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT, thread INTEGER NOT NULL, date INTEGER NOT NULL, ord INTEGER NOT NULL, text BLOB NOT NULL, outgoing INTEGER NOT NULL,
                status INTEGER NOT NULL, sub INTEGER NOT NULL, phone_id INTEGER NOT NULL DEFAULT 0, phone_date INTEGER NOT NULL DEFAULT 0, client TEXT NOT NULL DEFAULT '',
                accepted INTEGER NOT NULL DEFAULT 0, needs_new INTEGER NOT NULL DEFAULT 0, unconfirmed INTEGER NOT NULL DEFAULT 0, attempted INTEGER NOT NULL DEFAULT 0,
                unread INTEGER NOT NULL DEFAULT 0, announced INTEGER NOT NULL DEFAULT 0, removed INTEGER NOT NULL DEFAULT 0, wish INTEGER NOT NULL DEFAULT 0, is_mms INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX messages_place ON messages (thread, date, ord)",
            "CREATE INDEX messages_phone ON messages (phone_id, phone_date)",
            "CREATE INDEX messages_client ON messages (client)",
            "CREATE INDEX messages_unread ON messages (unread)",
            """CREATE TABLE mms (
                message INTEGER PRIMARY KEY, mms_id INTEGER NOT NULL, date INTEGER NOT NULL, phone_thread INTEGER NOT NULL, not_downloaded INTEGER NOT NULL, content BLOB NOT NULL)""",
            "CREATE INDEX mms_phone ON mms (mms_id, date)",
            """CREATE TABLE calls (
                id INTEGER PRIMARY KEY AUTOINCREMENT, phone_id INTEGER NOT NULL, date INTEGER NOT NULL, address BLOB NOT NULL, duration INTEGER NOT NULL, kind INTEGER NOT NULL,
                sub INTEGER NOT NULL, is_new INTEGER NOT NULL DEFAULT 0, removed INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX calls_date ON calls (date)",
            "CREATE INDEX calls_phone ON calls (phone_id, date)",
            "CREATE TABLE contacts (lookup TEXT PRIMARY KEY, data BLOB NOT NULL, starred INTEGER NOT NULL, generation INTEGER NOT NULL)",
            "CREATE TABLE photos (lookup TEXT PRIMARY KEY, jpeg BLOB NOT NULL)",
            "CREATE TABLE vals (name TEXT PRIMARY KEY, data BLOB NOT NULL)",
        )
    }
}

/** In every `IN (…)`, ids only: they are numbers of our own. */
internal fun List<Long>.sqlList(): String = joinToString(",", "(", ")")
