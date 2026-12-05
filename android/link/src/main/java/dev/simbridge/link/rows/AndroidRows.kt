package dev.simbridge.link.rows

import android.Manifest
import android.app.AppOpsManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Process
import android.provider.CallLog.Calls
import android.provider.Telephony.Mms
import android.provider.Telephony.Sms
import dev.simbridge.link.calllog.CallLogRows
import dev.simbridge.link.mms.MmsRows
import dev.simbridge.protocol.v1.RowKind

/** The phone's stores as [RowStore]s. Constant columns and numbers only: no text of an iPhone is in a selection. */
internal object AndroidRows {
    fun all(context: Context): Map<RowKind, RowStore> =
        mapOf(RowKind.ROW_KIND_SMS to SmsRows(context), RowKind.ROW_KIND_MMS to MmsRowStore(context), RowKind.ROW_KIND_CALL to CallRows(context))

    /** Android lets this app write messages. Not a permission: an app-op that the shell server may set. */
    fun mayWriteMessages(context: Context): Boolean =
        dev.simbridge.link.OldAndroid.checkOp(context, "android:write_sms", Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
}

/**
 * What the three have in common. Without its app-op a permission that looks granted gives an empty answer instead of an exception: that must
 * never look like "everything was deleted".
 */
internal abstract class ProviderRows(
    protected val context: Context,
    private val uri: Uri,
    private val permission: String,
    private val op: String,
    /** What is shown: without drafts and voicemail. */
    private val shown: String,
    private val columns: Array<String>,
) : RowStore {
    protected abstract fun row(c: Cursor): Row

    /** In the unit of the provider. */
    protected open fun date(ms: Long): Long = ms
    protected abstract val thread: String?
    protected abstract val received: String
    protected open val read: ContentValues? = null

    /**
     * Each row by its own address. The phone's own messages app (Samsung's keeps its own copy) hears of a change by another app only with the
     * address it was made at: at the address of all messages it cannot tell which, and keeps showing them unread or not deleted.
     */
    protected open val oneByOne = false

    override fun each(row: (Row) -> Unit) = query(shown, null) { c -> while (c.moveToNext()) row(row(c)) }

    override fun find(ids: List<Long>): List<Row> = ids.chunked(CHUNK).flatMap { some ->
        query("$shown AND $ID IN ${some.joinToString(",", "(", ")")}", null) { c -> generateSequence { if (c.moveToNext()) row(c) else null }.toList() }
    }

    override fun delete(rows: List<Row>) {
        if (oneByOne) return rows.forEach { context.contentResolver.delete(ContentUris.withAppendedId(uri, it.id), "$DATE = ${date(it.dateMs)}", null) }
        for (some in rows.chunked(CHUNK)) {
            context.contentResolver.delete(uri, some.joinToString(" OR ") { "($ID = ${it.id} AND $DATE = ${date(it.dateMs)})" }, null)
        }
    }

    private fun within(threadId: Long, bound: Bound): String =
        "$shown AND $ID <= ${bound.id} AND $DATE <= ${date(bound.dateMs)}" + if (threadId != 0L && thread != null) " AND $thread = $threadId" else ""

    override fun upTo(threadId: Long, bound: Bound, limit: Int): List<Long> = query(within(threadId, bound), "$ID DESC") { c ->
        val out = ArrayList<Long>()
        while (out.size < limit && c.moveToNext()) out += c.getLong(0)
        out
    }

    override fun deleteUpTo(threadId: Long, bound: Bound) {
        if (oneByOne) return each(within(threadId, bound)) { context.contentResolver.delete(it, null, null) }
        context.contentResolver.delete(uri, within(threadId, bound), null)
    }

    private fun unread(threadId: Long, bound: Bound) = "${within(threadId, bound)} AND $received AND ${Sms.READ} = 0"

    override fun markRead(threadId: Long, bound: Bound) {
        val read = read ?: return
        if (oneByOne) return each(unread(threadId, bound)) { context.contentResolver.update(it, read, null, null) }
        context.contentResolver.update(uri, read, unread(threadId, bound), null)
    }

    /** The address of each row that [where] finds, newest first. */
    private fun each(where: String, write: (Uri) -> Unit) =
        query(where, "$ID DESC") { c -> generateSequence { if (c.moveToNext()) c.getLong(0) else null }.toList() }
            .forEach { write(ContentUris.withAppendedId(uri, it)) }

    override fun unreadUpTo(threadId: Long, bound: Bound): Int = query(unread(threadId, bound), null) { it.count }

    private fun <T> query(where: String, order: String?, read: (Cursor) -> T): T {
        val allowed = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED &&
            dev.simbridge.link.OldAndroid.checkOp(context, op, Process.myUid(), context.packageName) in ALLOWED
        if (!allowed) throw SecurityException(permission)
        val cursor = context.contentResolver.query(uri, columns, where, null, order) ?: throw IllegalStateException("cannot be read")
        return cursor.use(read)
    }

    protected companion object {
        const val ID = "_id"
        const val DATE = "date"
        private const val CHUNK = 50

        /** MODE_DEFAULT: the permission decides. */
        private val ALLOWED = setOf(AppOpsManager.MODE_ALLOWED, AppOpsManager.MODE_DEFAULT, AppOpsManager.MODE_FOREGROUND)

        fun readAndSeen() = ContentValues().apply {
            put(Sms.READ, 1)
            put(Sms.SEEN, 1)
        }
    }
}

private class SmsRows(context: Context) : ProviderRows(
    context, Sms.CONTENT_URI, Manifest.permission.READ_SMS, AppOpsManager.OPSTR_READ_SMS, "${Sms.TYPE} != ${Sms.MESSAGE_TYPE_DRAFT}",
    arrayOf(Sms._ID, Sms.DATE, Sms.TYPE, Sms.READ, Sms.THREAD_ID, Sms.ADDRESS),
) {
    override val hasAddress = true
    override val mayBeEmpty = false
    override val dropsFrom = Int.MAX_VALUE
    override val thread = Sms.THREAD_ID
    override val received = "${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}"
    override val read = readAndSeen()
    override val oneByOne = true

    override fun row(c: Cursor) = Row(c.getLong(0), maxOf(0, c.getLong(1)), c.getInt(2) == Sms.MESSAGE_TYPE_INBOX, c.getInt(3) != 0, c.getLong(4), c.getString(5).orEmpty())
}

/** Its dates are whole seconds. */
private class MmsRowStore(context: Context) : ProviderRows(
    context, Mms.CONTENT_URI, Manifest.permission.READ_SMS, AppOpsManager.OPSTR_READ_SMS, "${Mms.MESSAGE_BOX} != ${Mms.MESSAGE_BOX_DRAFTS}",
    arrayOf(Mms._ID, Mms.DATE, Mms.MESSAGE_BOX, Mms.READ, Mms.THREAD_ID),
) {
    override val hasAddress = false
    override val mayBeEmpty = false
    override val dropsFrom = Int.MAX_VALUE
    override val thread = Mms.THREAD_ID

    /** Also a notice of what was not fetched. */
    override val received = "${Mms.MESSAGE_BOX} = ${Mms.MESSAGE_BOX_INBOX} AND ${Mms.MESSAGE_TYPE} IN (${MmsRows.RETRIEVED},${MmsRows.NOTIFICATION})"
    override val read = readAndSeen()
    override val oneByOne = true

    override fun date(ms: Long) = ms / 1_000
    override fun row(c: Cursor) = Row(c.getLong(0), maxOf(0, c.getLong(1)) * 1_000, c.getInt(2) == Mms.MESSAGE_BOX_INBOX, c.getInt(3) != 0, c.getLong(4))
}

private class CallRows(context: Context) : ProviderRows(
    context, Calls.CONTENT_URI, Manifest.permission.READ_CALL_LOG, AppOpsManager.OPSTR_READ_CALL_LOG, "${Calls.TYPE} != ${CallLogRows.VOICEMAIL}",
    arrayOf(Calls._ID, Calls.DATE, Calls.NUMBER, Calls.NUMBER_PRESENTATION),
) {
    override val hasAddress = true
    override val mayBeEmpty = true

    /** Android keeps 500 for each SIM. */
    override val dropsFrom = 450
    override val thread: String? = null
    override val received = "1 = 0"

    /** The date of a call does not move. */
    override fun row(c: Cursor) = Row(c.getLong(0), maxOf(0, c.getLong(1)), received = true, read = false, address = CallLogRows.address(c.getString(2), c.getInt(3)))
    override fun markRead(threadId: Long, bound: Bound) = Unit
    override fun unreadUpTo(threadId: Long, bound: Bound) = 0
}
