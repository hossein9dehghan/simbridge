package dev.simbridge.link.history

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.TransportKind
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** What is remembered: that something happened, and when. Never who, and never content. */
enum class LinkEvent {
    PROCESS_START,
    ADAPTER_ON,
    ADAPTER_OFF,
    ADVERTISING_ON,
    ADVERTISING_OFF,
    ADVERTISING_FAILED,

    /** A Bluetooth device used our service for the first time on its connection. */
    CONNECTED,

    /** [HistoryEntry.over] says how. */
    SESSION_OPENED,

    /** [HistoryEntry.over] and [HistoryEntry.end]; with [SessionEnd.HANDSHAKE] there was none. */
    SESSION_CLOSED,

    /** A closed session was left on an open Bluetooth link, so the GATT server was closed and opened again. */
    SERVER_REOPENED,

    /** Our process is new, and an iPhone's link is older than it: the iPhone was told to begin again. */
    STALE_LINK,

    /** Something unconfirmed was sent again. */
    RESEND,

    /** The helper's pairing with this phone's own Wireless debugging was renewed. */
    KEY_RENEWED,
    WAKE_LOCK_OVER_LIMIT,
}

/** Why a session ended, coarsely. */
enum class SessionEnd { PEER, NO_ACK, SILENCE, REPLACED, TURNED_OFF, HANDSHAKE, PROTOCOL, UNPAIRED, OVERLOAD }

data class HistoryEntry(val timeMs: Long, val event: LinkEvent, val over: TransportKind? = null, val end: SessionEnd? = null)

/**
 * The last [CAPACITY] events, in app-private storage that is never backed up. Adding returns at once; the file is written
 * on [executor], which must keep the CPU awake. Thread-safe.
 */
internal class ConnectionHistory(
    file: File,
    private val executor: Executor,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    private val file = AtomicTextFile(file)
    private val fresh = ArrayList<HistoryEntry>()
    private var ring: ArrayDeque<HistoryEntry>? = null
    private var writing = false

    fun add(event: LinkEvent, over: TransportKind? = null, end: SessionEnd? = null) {
        synchronized(this) {
            fresh += HistoryEntry(wallClockMs(), event, over, end)
            if (writing) return
            writing = true
        }
        try {
            executor.execute(::write)
        } catch (_: RejectedExecutionException) {
            synchronized(this) { writing = false }
        }
    }

    /** Blocking. The oldest first. */
    fun entries(): List<HistoryEntry> = synchronized(this) { merged() }

    private fun write() {
        val lines = synchronized(this) {
            writing = false
            merged().map(::line)
        }
        try {
            file.write(listOf(HEADER) + lines)
        } catch (_: IOException) {
            // Only a diary: the next event tries again.
        }
    }

    private fun merged(): List<HistoryEntry> {
        val all = ring ?: ArrayDeque(load()).also { ring = it }
        all.addAll(fresh)
        fresh.clear()
        while (all.size > CAPACITY) all.removeFirst()
        return all.toList()
    }

    private fun load(): List<HistoryEntry> {
        val lines = try {
            file.read().orEmpty()
        } catch (_: IOException) {
            return emptyList()
        }
        return if (lines.firstOrNull() == HEADER) lines.drop(1).mapNotNull(::parse) else emptyList()
    }

    private fun line(e: HistoryEntry) = "${e.timeMs} ${e.event} ${e.over ?: "-"} ${e.end ?: "-"}"

    private fun parse(line: String): HistoryEntry? {
        val f = line.split(' ')
        if (f.size != 4) return null
        return HistoryEntry(
            f[0].toLongOrNull() ?: return null,
            LinkEvent.entries.firstOrNull { it.name == f[1] } ?: return null,
            TransportKind.entries.firstOrNull { it.name == f[2] },
            SessionEnd.entries.firstOrNull { it.name == f[3] },
        )
    }

    companion object {
        const val CAPACITY = 300
        private const val HEADER = "simbridge-history-1"
        private val TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

        /** One line per entry, for sharing. */
        fun text(entries: List<HistoryEntry>, zone: ZoneId = ZoneId.systemDefault()): String = entries.joinToString("") { e ->
            listOfNotNull(TIME.format(Instant.ofEpochMilli(e.timeMs).atZone(zone)), e.event, e.over, e.end).joinToString(" ", postfix = "\n")
        }

        fun category(reason: CloseReason): SessionEnd = when (reason) {
            CloseReason.PEER_CLOSED -> SessionEnd.PEER
            CloseReason.LOCAL_CLOSE -> SessionEnd.TURNED_OFF
            CloseReason.HANDSHAKE_FAILED, CloseReason.HANDSHAKE_TIMEOUT, CloseReason.AUDIO_WITHOUT_CONTROL -> SessionEnd.HANDSHAKE
            CloseReason.IDLE_TIMEOUT -> SessionEnd.SILENCE
            CloseReason.NO_ACK -> SessionEnd.NO_ACK
            CloseReason.REPLACED -> SessionEnd.REPLACED
            CloseReason.PROTOCOL_VIOLATION -> SessionEnd.PROTOCOL
            CloseReason.UNPAIRED -> SessionEnd.UNPAIRED
            CloseReason.OVERFLOW -> SessionEnd.OVERLOAD
        }
    }
}

/** Notes sessions on their way to [inner]. */
internal class HistoryListener(private val inner: LinkListener, private val history: ConnectionHistory) : LinkListener by inner {
    override fun onSessionOpened(session: ControlSession) {
        history.add(LinkEvent.SESSION_OPENED, session.kind)
        inner.onSessionOpened(session)
    }

    override fun onSessionClosed(session: ControlSession, reason: CloseReason) {
        history.add(LinkEvent.SESSION_CLOSED, session.kind, ConnectionHistory.category(reason))
        inner.onSessionClosed(session, reason)
    }

    override fun onConnectionClosed(kind: TransportKind, reason: CloseReason) {
        val handshake = reason == CloseReason.HANDSHAKE_FAILED || reason == CloseReason.HANDSHAKE_TIMEOUT
        if (handshake) history.add(LinkEvent.SESSION_CLOSED, kind, SessionEnd.HANDSHAKE)
        inner.onConnectionClosed(kind, reason)
    }
}
