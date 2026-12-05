package dev.simbridge.link

import dev.simbridge.link.audio.AudioBridge
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.Executors

class EventSplitTest {
    private val audio = Executors.newSingleThreadScheduledExecutor()
    private val waiting = ArrayDeque<Runnable>()
    private val seen = ArrayList<String>()
    private val hub = object : LinkListener {
        override fun onSessionOpened(session: ControlSession) { seen += "opened" }
        override fun onRequest(request: LinkRequest) { seen += "request ${request.envelope.requestId}" }
        override fun onResponse(session: ControlSession, envelope: Envelope) { seen += "response"; error("bug") }
        override fun onSessionClosed(session: ControlSession, reason: CloseReason) { seen += "closed" }
    }
    private val split = EventSplit(hub, { waiting.addLast(it) }, AudioBridge(audio, LinkClock { 0 }, { null }), maxWaiting = 3)
    private val session = FakeSession()

    @After
    fun tearDown() {
        audio.shutdownNow()
    }

    private fun drain() {
        while (waiting.isNotEmpty()) waiting.removeFirst().run()
    }

    @Test
    fun `keeps the order and survives a bug`() {
        split.onSessionOpened(session)
        split.onRequest(session.request(1) {})
        split.onResponse(session, Envelope.getDefaultInstance())
        split.onRequest(session.request(2) {})
        split.onSessionClosed(session, CloseReason.PEER_CLOSED)
        assertEquals(emptyList<String>(), seen)
        drain()
        assertEquals(listOf("opened", "request 1", "response", "request 2", "closed"), seen)
    }

    @Test
    fun `requests of a closed session are dropped`() {
        split.onRequest(session.request(1) {})
        session.close()
        drain()
        assertEquals(emptyList<String>(), seen)
    }

    @Test
    fun `too much waiting closes the session, but not over time`() {
        for (i in 1..10L) {
            split.onRequest(session.request(i) {})
            split.onRequest(session.request(i) {})
            split.onRequest(session.request(i) {})
            drain()
        }
        assertEquals(30, seen.size)
        val other = FakeSession()
        repeat(4) { split.onRequest(session.request(1) {}) }
        split.onRequest(other.request(1) {})
        assertFalse(session.isOpen)
        assertEquals(true, other.isOpen)
        drain()
        assertEquals("only the other session's", 31, seen.size)
    }
}
