package dev.simbridge.link.rows

import dev.simbridge.protocol.v1.PhoneAccess

/** The user's two switches, and whether Android goes along; implemented by the app. Any thread. */
interface RowsPort {
    val messages: PhoneAccess.State
    val calls: PhoneAccess.State
}

/** One SMS, MMS or call, without its content. Not a data class: `toString` must not print the address. */
internal class Row(val id: Long, val dateMs: Long, val received: Boolean, val read: Boolean, val threadId: Long = 0, val address: String? = null)

/** Up to here: neither newer nor of a larger id. */
internal class Bound(val id: Long, val dateMs: Long)

/**
 * The phone's rows of one kind, to be looked at and deleted. Methods throw [SecurityException] without the permission to read or write, and another
 * exception when the store cannot be read right now. Android may ignore writes in silence.
 */
internal interface RowStore {
    /** An MMS has several addresses, which are not looked at. */
    val hasAddress: Boolean

    /** Otherwise an empty store is no proof that everything was deleted. */
    val mayBeEmpty: Boolean

    /** From so many rows on Android drops the oldest by itself. */
    val dropsFrom: Int

    /** Every row in any order, without drafts and voicemail; [Row.address] and [Row.threadId] may be left out. */
    fun each(row: (Row) -> Unit)

    /** Those of them that are there, with everything. */
    fun find(ids: List<Long>): List<Row>

    /** Exactly these: an id that has another date now is left alone. */
    fun delete(rows: List<Row>)

    /** Ids of what is in [threadId] (0: everywhere) up to [bound], at most [limit]. */
    fun upTo(threadId: Long, bound: Bound, limit: Int): List<Long>

    fun deleteUpTo(threadId: Long, bound: Bound)

    /** Received ones only. */
    fun markRead(threadId: Long, bound: Bound)

    fun unreadUpTo(threadId: Long, bound: Bound): Int
}
