package dev.simbridge.link.calllog

import dev.simbridge.protocol.v1.CallLogEntry

/**
 * Read access to the phone's call log. Methods throw [SecurityException] without READ_CALL_LOG, and another exception
 * when the log cannot be read right now (which is not the same as an empty log).
 * Never log a [CallLogEntry]: its `toString` prints the number.
 */
interface CallLogStore {
    /** The highest row id, 0 if the log is empty. */
    fun maxId(): Long

    /** Newest first, from [sinceMs] on and strictly older than [beforeMs] (0 = no bound), at most [limit]. */
    fun rows(sinceMs: Long, beforeMs: Long, limit: Int): List<CallLogEntry>

    /** Rows of exactly one date, at most [limit]. */
    fun rowsAt(dateMs: Long, limit: Int): List<CallLogEntry>

    /** Rows with an id above [id]; the [limit] highest of them, highest id first. */
    fun after(id: Long, limit: Int): List<CallLogEntry>
}

/** A SIM's calling account, as Telecom names it in the call log. */
internal class SimAccount(val component: String, val id: String, val subscriptionId: Int)

/** How Android's rows become ours. The numbers are those of `android.provider.CallLog.Calls`. */
internal object CallLogRows {
    const val VOICEMAIL = 4
    private const val PRESENTATION_ALLOWED = 1
    private const val MAX_ADDRESS = 64

    fun entry(id: Long, number: String?, presentation: Int, dateMs: Long, durationS: Long, type: Int, subscriptionId: Int): CallLogEntry =
        CallLogEntry.newBuilder()
            .setId(id)
            .setAddress(address(number, presentation))
            .setDateMs(maxOf(0L, dateMs))
            .setDurationS(durationS.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .setType(type(type))
            .setSubscriptionId(maxOf(0, subscriptionId))
            .build()

    /** Android's REJECTED is 5 and its BLOCKED 6; ours are 4 and 5. */
    fun type(android: Int): CallLogEntry.Type = when (android) {
        1 -> CallLogEntry.Type.INCOMING
        2 -> CallLogEntry.Type.OUTGOING
        3 -> CallLogEntry.Type.MISSED
        5 -> CallLogEntry.Type.REJECTED
        6 -> CallLogEntry.Type.BLOCKED
        else -> CallLogEntry.Type.TYPE_UNSPECIFIED // answered on another device, or a maker's own; never a missed call
    }

    fun address(number: String?, presentation: Int): String {
        // -1, -2, -3: how old versions wrote unknown, private and payphone.
        if (presentation != PRESENTATION_ALLOWED || number == null || (number.startsWith('-') && number.drop(1).all(Char::isDigit))) return ""
        return number.trim().take(MAX_ADDRESS)
    }

    /**
     * The SIM of a row, 0 if unknown (a removed SIM, an internet call). The account id is the subscription id on newer
     * systems and the SIM's serial number on older ones; only Telecom's own list tells.
     */
    fun subscription(component: String?, id: String?, accounts: List<SimAccount>): Int {
        if (id.isNullOrEmpty()) return 0
        val sameId = accounts.filter { it.id == id }
        val match = if (component.isNullOrEmpty()) sameId.singleOrNull() else sameId.firstOrNull { it.component == component }
        return match?.subscriptionId ?: 0
    }
}
