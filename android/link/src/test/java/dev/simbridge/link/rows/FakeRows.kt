package dev.simbridge.link.rows

import java.util.TreeMap

/** Rows as Android's providers keep them. Ids of the newest deleted ones are used again. */
internal class FakeRows(override val hasAddress: Boolean = true, override val mayBeEmpty: Boolean = false, override val dropsFrom: Int = Int.MAX_VALUE) : RowStore {
    class R(val id: Long, var date: Long, val received: Boolean, var read: Boolean, val thread: Long, val address: String)

    val rows = TreeMap<Long, R>()
    var denied = false

    /** Android ignores writes in silence. */
    var deaf = false
    var looks = 0
    var writes = 0

    fun add(date: Long, received: Boolean = true, read: Boolean = false, thread: Long = 1, address: String = "+15550100", id: Long = (rows.keys.lastOrNull() ?: 0) + 1): Long {
        rows[id] = R(id, date, received, read, thread, address)
        return id
    }

    private fun check() {
        if (denied) throw SecurityException("fake")
    }

    private fun R.row() = Row(id, date, received, read, thread, address)

    override fun each(row: (Row) -> Unit) {
        check()
        looks++
        rows.values.forEach { row(Row(it.id, it.date, it.received, it.read)) }
    }

    override fun find(ids: List<Long>): List<Row> {
        check()
        return ids.mapNotNull { rows[it]?.row() }.reversed()
    }

    private fun write(action: () -> Unit) {
        check()
        writes++
        if (!deaf) action()
    }

    override fun delete(rows: List<Row>) = write { rows.forEach { r -> if (this.rows[r.id]?.date == r.dateMs) this.rows.remove(r.id) } }

    private fun within(thread: Long, bound: Bound) = rows.values.filter { it.id <= bound.id && it.date <= bound.dateMs && (thread == 0L || it.thread == thread) }

    override fun upTo(threadId: Long, bound: Bound, limit: Int): List<Long> {
        check()
        return within(threadId, bound).map { it.id }.reversed().take(limit)
    }

    override fun deleteUpTo(threadId: Long, bound: Bound) = write { within(threadId, bound).forEach { rows.remove(it.id) } }
    override fun markRead(threadId: Long, bound: Bound) = write { within(threadId, bound).forEach { if (it.received) it.read = true } }

    override fun unreadUpTo(threadId: Long, bound: Bound): Int {
        check()
        return within(threadId, bound).count { it.received && !it.read }
    }
}
