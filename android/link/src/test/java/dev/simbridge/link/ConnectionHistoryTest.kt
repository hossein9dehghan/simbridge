package dev.simbridge.link

import dev.simbridge.link.history.ConnectionHistory
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.HistoryListener
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class ConnectionHistoryTest {
    private val file = File(tempDir(), "history")
    private var now = 1_764_000_000_000
    private val waiting = ArrayDeque<Runnable>()
    private fun history(executor: Executor = Executor { waiting += it }) = ConnectionHistory(file, executor) { now++ }
    private fun run() {
        while (true) (waiting.removeFirstOrNull() ?: return).run()
    }

    @Test
    fun `the last 300 events survive the process`() {
        val first = history()
        repeat(1_000) { first.add(LinkEvent.entries[it % LinkEvent.entries.size]) }
        assertEquals("written once for all that came meanwhile", 1, waiting.size)
        run()
        assertEquals(300, first.entries().size)
        assertEquals(301, file.readLines().size)
        val second = history()
        second.add(LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.NO_ACK)
        assertEquals("not written yet, and the oldest is gone", 300, second.entries().size)
        assertEquals(first.entries().drop(1), second.entries().dropLast(1))
        run()
        assertEquals(second.entries(), history().entries())
        assertTrue(file.length() < 20_000)
    }

    @Test
    fun `a damaged or unwritable file costs entries, nothing else`() {
        file.writeText("simbridge-history-1\nx y z\n5 CONNECTED - -\n6 NO_SUCH_EVENT - -\nnothing\n")
        assertEquals(listOf(HistoryEntry(5, LinkEvent.CONNECTED)), history().entries())
        file.writeText("something else\n5 CONNECTED - -\n")
        assertEquals(emptyList<HistoryEntry>(), history().entries())
        val blocked = ConnectionHistory(File(tempDir().also { it.setWritable(false) }, "history"), Runnable::run) { 1 }
        blocked.add(LinkEvent.CONNECTED)
        assertEquals(1, blocked.entries().size)
        val down = ConnectionHistory(file, { throw RejectedExecutionException() }) { 1 }
        repeat(2) { down.add(LinkEvent.CONNECTED) }
        assertEquals(2, down.entries().size)
    }

    @Test
    fun `as text`() {
        val entries = listOf(
            HistoryEntry(0, LinkEvent.PROCESS_START),
            HistoryEntry(3_661_000, LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.NO_ACK),
        )
        assertEquals("1970-01-01 00:00:00 PROCESS_START\n1970-01-01 01:01:01 SESSION_CLOSED GATT NO_ACK\n", ConnectionHistory.text(entries, ZoneOffset.UTC))
    }

    @Test
    fun `an entry can hold nothing but a time and kinds`() {
        val fields = HistoryEntry::class.java.declaredFields.filter { !it.isSynthetic }.associate { it.name to it.type }
        assertEquals(
            mapOf("timeMs" to Long::class.javaPrimitiveType, "event" to LinkEvent::class.java, "over" to TransportKind::class.java, "end" to SessionEnd::class.java),
            fields,
        )
    }

    @Test
    fun `sessions, and handshakes that failed`() {
        val h = history()
        val heard = ArrayList<String>()
        val listener = HistoryListener(
            object : LinkListener {
                override fun onSessionOpened(session: dev.simbridge.protocol.link.ControlSession) { heard += "open" }
                override fun onSessionClosed(session: dev.simbridge.protocol.link.ControlSession, reason: CloseReason) { heard += "closed" }
                override fun onConnectionClosed(kind: TransportKind, reason: CloseReason) { heard += "ended" }
                override fun onPaired(peerStaticKey: ByteArray) { heard += "paired" }
            },
            h,
        )
        val s = FakeSession(TransportKind.GATT)
        listener.onSessionOpened(s)
        listener.onSessionClosed(s, CloseReason.NO_ACK)
        listener.onConnectionClosed(TransportKind.GATT, CloseReason.NO_ACK)
        listener.onConnectionClosed(TransportKind.TCP, CloseReason.HANDSHAKE_TIMEOUT)
        listener.onPaired(ByteArray(0))
        assertEquals(listOf("open", "closed", "ended", "ended", "paired"), heard)
        assertEquals(
            listOf(
                Triple(LinkEvent.SESSION_OPENED, TransportKind.GATT, null),
                Triple(LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.NO_ACK),
                Triple(LinkEvent.SESSION_CLOSED, TransportKind.TCP, SessionEnd.HANDSHAKE),
            ),
            h.entries().map { Triple(it.event, it.over, it.end) },
        )
    }
}
