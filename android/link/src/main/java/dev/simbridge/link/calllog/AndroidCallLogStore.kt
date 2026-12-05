package dev.simbridge.link.calllog

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.os.Handler
import android.os.Looper
import android.provider.CallLog.Calls
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import dev.simbridge.link.call.Sims
import dev.simbridge.protocol.v1.CallLogEntry

/** The system call log. Without voicemail, which is not in v1. */
internal class AndroidCallLogStore(private val context: Context) : CallLogStore {
    private val telecom = context.getSystemService(TelecomManager::class.java)

    override fun maxId(): Long = query(arrayOf(Calls._ID), null, emptyArray(), "$ID DESC", 1) { c -> if (c.moveToNext()) c.getLong(0) else 0L }

    override fun rows(sinceMs: Long, beforeMs: Long, limit: Int): List<CallLogEntry> {
        val args = arrayListOf(sinceMs.toString())
        var where = "$CALLS AND $DATE >= ?"
        if (beforeMs != 0L) {
            where += " AND $DATE < ?"
            args += beforeMs.toString()
        }
        return entries(where, args.toTypedArray(), "$DATE DESC, $ID DESC", limit)
    }

    override fun rowsAt(dateMs: Long, limit: Int) = entries("$CALLS AND $DATE = ?", arrayOf(dateMs.toString()), "$ID DESC", limit)

    override fun after(id: Long, limit: Int) = entries("$CALLS AND $ID > ?", arrayOf(id.toString()), "$ID DESC", limit)

    /** Calls [onChange] (on the main thread) whenever the log changes; returns a function that stops it. */
    fun observe(onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        context.contentResolver.registerContentObserver(Calls.CONTENT_URI, true, observer)
        return { context.contentResolver.unregisterContentObserver(observer) }
    }

    private fun entries(where: String, args: Array<String>, order: String, limit: Int): List<CallLogEntry> {
        val accounts = accounts()
        return query(COLUMNS, where, args, order, limit) { c ->
            val out = ArrayList<CallLogEntry>()
            while (out.size < limit && c.moveToNext()) {
                out += CallLogRows.entry(
                    id = c.getLong(0), number = c.getString(1), presentation = c.getInt(2), dateMs = c.getLong(3), durationS = c.getLong(4),
                    type = c.getInt(5), subscriptionId = CallLogRows.subscription(c.getString(6), c.getString(7), accounts),
                )
            }
            out
        }
    }

    @SuppressLint("MissingPermission") // without it the SIM is unknown
    private fun accounts(): List<SimAccount> = try {
        telecom.callCapablePhoneAccounts.mapNotNull { handle ->
            val subscription = Sims.subscription(context, handle)
            if (subscription == SubscriptionManager.INVALID_SUBSCRIPTION_ID) null
            else SimAccount(handle.componentName.flattenToString(), handle.id, subscription)
        }
    } catch (_: SecurityException) {
        emptyList()
    } catch (_: UnsupportedOperationException) {
        emptyList() // a device without calls
    }

    private fun <T> query(columns: Array<String>, where: String?, args: Array<String>, order: String, limit: Int, read: (Cursor) -> T): T {
        if (context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("READ_CALL_LOG")
        }
        val uri = Calls.CONTENT_URI.buildUpon().appendQueryParameter(Calls.LIMIT_PARAM_KEY, limit.toString()).build()
        val cursor = context.contentResolver.query(uri, columns, where, args, order) ?: throw IllegalStateException("no call log")
        return cursor.use(read)
    }

    private companion object {
        const val ID = Calls._ID
        const val DATE = Calls.DATE
        const val CALLS = "${Calls.TYPE} != ${CallLogRows.VOICEMAIL}"
        val COLUMNS = arrayOf(
            Calls._ID, Calls.NUMBER, Calls.NUMBER_PRESENTATION, Calls.DATE, Calls.DURATION, Calls.TYPE,
            Calls.PHONE_ACCOUNT_COMPONENT_NAME, Calls.PHONE_ACCOUNT_ID,
        )
    }
}
