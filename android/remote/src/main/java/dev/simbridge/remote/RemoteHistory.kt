package dev.simbridge.remote

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.ble.DisconnectReason
import dev.simbridge.remote.link.EndReason
import dev.simbridge.remote.link.LinkNote
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** What happened to the connection, and when. Never who, and never content. */
enum class RemoteEvent {
    PROCESS_START, BLUETOOTH_ON, BLUETOOTH_OFF, CONNECTED, DISCONNECTED, WOKEN, WOKEN_BY_PHONE, SESSION_OPENED, SESSION_CLOSED, MESSAGES_MOVED, SOUND_MOVED, CHECKED, NO_ANSWER
}

data class RemoteEntry(val timeMs: Long, val event: RemoteEvent, val over: TransportKind? = null, val why: String? = null)

/** The last [CAPACITY] events, in storage that is never backed up. Adding returns at once; the file is written on [executor]. Thread-safe. */
class RemoteHistory(private val file: AtomicTextFile, private val executor: Executor, private val wallClockMs: () -> Long = System::currentTimeMillis) {
    private val fresh = ArrayList<RemoteEntry>()
    private var ring: ArrayDeque<RemoteEntry>? = null
    private var writing = false

    fun add(note: LinkNote) {
        when (note) {
            is LinkNote.Bluetooth -> add(if (note.on) RemoteEvent.BLUETOOTH_ON else RemoteEvent.BLUETOOTH_OFF)
            LinkNote.Connected -> add(RemoteEvent.CONNECTED)
            is LinkNote.Disconnected -> add(RemoteEvent.DISCONNECTED, why = note.reason.name)
            is LinkNote.Woken -> add(RemoteEvent.WOKEN)
            LinkNote.WokenByPhone -> add(RemoteEvent.WOKEN_BY_PHONE)
            is LinkNote.SessionOpened -> add(RemoteEvent.SESSION_OPENED, note.kind)
            is LinkNote.SessionClosed -> add(RemoteEvent.SESSION_CLOSED, note.kind, note.reason.name)
            is LinkNote.MessagesMoved -> add(RemoteEvent.MESSAGES_MOVED, note.kind)
            is LinkNote.SoundMoved -> add(RemoteEvent.SOUND_MOVED, note.kind)
            is LinkNote.Checked -> add(if (note.answered) RemoteEvent.CHECKED else RemoteEvent.NO_ANSWER, note.kind)
        }
    }

    fun add(event: RemoteEvent, over: TransportKind? = null, why: String? = null) {
        synchronized(this) {
            fresh += RemoteEntry(wallClockMs(), event, over, why)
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
    fun entries(): List<RemoteEntry> = synchronized(this) { merged() }

    fun clear() {
        synchronized(this) {
            fresh.clear()
            ring = ArrayDeque()
        }
        try {
            file.delete()
        } catch (_: IOException) {
        }
    }

    private fun write() {
        val lines = synchronized(this) {
            writing = false
            merged().map { "${it.timeMs} ${it.event} ${it.over ?: "-"} ${it.why ?: "-"}" }
        }
        try {
            file.write(listOf(HEADER) + lines)
        } catch (_: IOException) {
            // Only a diary: the next event tries again.
        }
    }

    private fun merged(): List<RemoteEntry> {
        val all = ring ?: ArrayDeque(load()).also { ring = it }
        all.addAll(fresh)
        fresh.clear()
        while (all.size > CAPACITY) all.removeFirst()
        return all.toList()
    }

    private fun load(): List<RemoteEntry> {
        val lines = try {
            file.read().orEmpty()
        } catch (_: IOException) {
            return emptyList()
        }
        return if (lines.firstOrNull() == HEADER) lines.drop(1).mapNotNull(::parse) else emptyList()
    }

    private fun parse(line: String): RemoteEntry? {
        val f = line.split(' ')
        if (f.size != 4) return null
        val known = EndReason.entries.map { it.name } + DisconnectReason.entries.map { it.name }
        return RemoteEntry(
            f[0].toLongOrNull() ?: return null, RemoteEvent.entries.firstOrNull { it.name == f[1] } ?: return null, TransportKind.entries.firstOrNull { it.name == f[2] },
            f[3].takeIf { it in known },
        )
    }

    companion object {
        const val CAPACITY = 300
        private const val HEADER = "simbridge-remote-history-1"
    }
}
