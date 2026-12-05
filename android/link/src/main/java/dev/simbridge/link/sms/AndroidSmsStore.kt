package dev.simbridge.link.sms

import android.content.Context
import android.database.ContentObserver
import android.database.Cursor
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import dev.simbridge.protocol.v1.SmsMessage

/** The system message provider. */
internal class AndroidSmsStore(private val context: Context) : SmsStore {
    override fun maxInboxId(): Long =
        query(arrayOf(Telephony.Sms._ID), "$TYPE = ${Telephony.Sms.MESSAGE_TYPE_INBOX}", emptyArray(), "$ID DESC") { c ->
            if (c.moveToNext()) c.getLong(0) else 0L
        } ?: 0L

    override fun inboxAfter(id: Long, limit: Int): List<SmsMessage> =
        messages("$ID > ? AND $TYPE = ${Telephony.Sms.MESSAGE_TYPE_INBOX}", arrayOf(id.toString()), "$ID ASC", limit)

    override fun history(threadId: Long, beforeDateMs: Long, limit: Int): List<SmsMessage> {
        val args = ArrayList<String>()
        val where = buildString {
            append("$TYPE != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}")
            if (threadId != 0L) append(" AND $THREAD = ?").also { args += threadId.toString() }
            if (beforeDateMs != 0L) append(" AND $DATE < ?").also { args += beforeDateMs.toString() }
        }
        return messages(where, args.toTypedArray(), "$DATE DESC, $ID DESC", limit)
    }

    override fun historyAt(threadId: Long, dateMs: Long, limit: Int): List<SmsMessage> {
        val args = arrayListOf(dateMs.toString())
        var where = "$TYPE != ${Telephony.Sms.MESSAGE_TYPE_DRAFT} AND $DATE = ?"
        if (threadId != 0L) {
            where += " AND $THREAD = ?"
            args += threadId.toString()
        }
        return messages(where, args.toTypedArray(), "$ID DESC", limit)
    }

    override fun byId(id: Long): SmsMessage? =
        messages("$ID = ? AND $TYPE != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}", arrayOf(id.toString()), "$ID DESC", 1).firstOrNull()

    /** Calls [onChange] (on the main thread) whenever messages change; returns a function that stops it. */
    fun observe(onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        context.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        return { context.contentResolver.unregisterContentObserver(observer) }
    }

    private fun messages(where: String, args: Array<String>, order: String, limit: Int): List<SmsMessage> =
        // Reading stops after `limit` rows instead of using LIMIT in the sort order, which providers may reject.
        query(COLUMNS, where, args, order) { c ->
            val out = ArrayList<SmsMessage>()
            while (out.size < limit && c.moveToNext()) out += message(c)
            out
        } ?: emptyList()

    private fun message(c: Cursor): SmsMessage = SmsMessage.newBuilder()
        .setId(c.getLong(0))
        .setThreadId(c.getLong(1))
        .setAddress(c.getString(2).orEmpty())
        .setBody(c.getString(3).orEmpty())
        .setDateMs(maxOf(0L, c.getLong(4)))
        .setBox(box(c.getInt(5)))
        .setRead(c.getInt(6) != 0)
        .setSubscriptionId(maxOf(0, c.getInt(7)))
        .build()

    private fun box(type: Int): SmsMessage.Box = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> SmsMessage.Box.INBOX
        Telephony.Sms.MESSAGE_TYPE_SENT -> SmsMessage.Box.SENT
        Telephony.Sms.MESSAGE_TYPE_OUTBOX -> SmsMessage.Box.OUTBOX
        Telephony.Sms.MESSAGE_TYPE_FAILED -> SmsMessage.Box.FAILED
        Telephony.Sms.MESSAGE_TYPE_QUEUED -> SmsMessage.Box.QUEUED
        else -> SmsMessage.Box.BOX_UNSPECIFIED
    }

    private fun <T> query(columns: Array<String>, where: String, args: Array<String>, order: String, read: (Cursor) -> T): T? =
        context.contentResolver.query(Telephony.Sms.CONTENT_URI, columns, where, args, order)?.use(read)

    private companion object {
        const val ID = Telephony.Sms._ID
        const val TYPE = Telephony.Sms.TYPE
        const val THREAD = Telephony.Sms.THREAD_ID
        const val DATE = Telephony.Sms.DATE
        val COLUMNS = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE,
            Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.SUBSCRIPTION_ID,
        )
    }
}
