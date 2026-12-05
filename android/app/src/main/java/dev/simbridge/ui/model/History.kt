package dev.simbridge.ui.model

import dev.simbridge.R
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.protocol.link.TransportKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// The connection history in plain language. No Android here.

/** One day's events, the newest first. */
internal data class HistoryDay(val date: LocalDate, val entries: List<HistoryEntry>)

/** The newest first. A day can come twice: the phone's clock may have been turned back, and the order is kept. */
internal fun historyDays(entries: List<HistoryEntry>, zone: ZoneId): List<HistoryDay> {
    val days = ArrayList<HistoryDay>()
    for (entry in entries.asReversed()) {
        val date = Instant.ofEpochMilli(entry.timeMs).atZone(zone).toLocalDate()
        val last = days.lastOrNull()
        if (last?.date == date) days[days.lastIndex] = last.copy(entries = last.entries + entry) else days += HistoryDay(date, listOf(entry))
    }
    return days
}

/** [over]: the way that [title] names; null if it names none. [reason]: one more sentence. */
internal data class HistoryLine(val title: Int, val over: Int? = null, val reason: Int? = null)

internal fun historyLine(entry: HistoryEntry): HistoryLine {
    val over = when (entry.over) {
        TransportKind.TCP -> R.string.wifi
        TransportKind.GATT, TransportKind.L2CAP -> R.string.bluetooth
        null -> null
    }
    fun line(plain: Int, named: Int, reason: Int? = null) = HistoryLine(if (over == null) plain else named, over, reason)
    return when (entry.event) {
        LinkEvent.PROCESS_START -> HistoryLine(R.string.event_started)
        LinkEvent.ADAPTER_ON -> HistoryLine(R.string.event_adapter_on)
        LinkEvent.ADAPTER_OFF -> HistoryLine(R.string.event_adapter_off)
        LinkEvent.ADVERTISING_ON -> HistoryLine(R.string.event_advertising_on)
        LinkEvent.ADVERTISING_OFF -> HistoryLine(R.string.event_advertising_off)
        LinkEvent.ADVERTISING_FAILED -> HistoryLine(R.string.event_advertising_failed)
        LinkEvent.CONNECTED -> HistoryLine(R.string.event_reached)
        LinkEvent.SESSION_OPENED -> line(R.string.event_opened, R.string.event_opened_over)
        LinkEvent.SESSION_CLOSED ->
            if (entry.end == SessionEnd.HANDSHAKE) {
                line(R.string.event_attempt, R.string.event_attempt_over, R.string.end_handshake)
            } else {
                line(R.string.event_closed, R.string.event_closed_over, entry.end?.let(::reason))
            }
        LinkEvent.SERVER_REOPENED -> HistoryLine(R.string.event_reopened, reason = R.string.event_reopened_text)
        LinkEvent.STALE_LINK -> HistoryLine(R.string.event_stale, reason = R.string.event_stale_text)
        LinkEvent.RESEND -> HistoryLine(R.string.event_resend, reason = R.string.event_resend_text)
        LinkEvent.KEY_RENEWED -> HistoryLine(R.string.event_key_renewed, reason = R.string.event_key_renewed_text)
        LinkEvent.WAKE_LOCK_OVER_LIMIT -> HistoryLine(R.string.event_awake, reason = R.string.event_awake_text)
    }
}

private fun reason(end: SessionEnd): Int = when (end) {
    SessionEnd.PEER -> R.string.end_peer
    SessionEnd.NO_ACK -> R.string.end_no_ack
    SessionEnd.SILENCE -> R.string.end_silence
    SessionEnd.REPLACED -> R.string.end_replaced
    SessionEnd.TURNED_OFF -> R.string.end_here
    SessionEnd.HANDSHAKE -> R.string.end_handshake
    SessionEnd.PROTOCOL -> R.string.end_protocol
    SessionEnd.UNPAIRED -> R.string.end_unpaired
    SessionEnd.OVERLOAD -> R.string.end_overload
}
