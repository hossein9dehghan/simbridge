package dev.simbridge.link.calllog

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.harness.FakeCallLog
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.crypto.Records
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogEntry.Type
import dev.simbridge.protocol.v1.CallLogPage
import dev.simbridge.protocol.v1.CallLogSyncRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class CallLogSyncTest {
    private val log = FakeCallLog()
    private val marks = MapWatermarks()
    private val time = FakeTime()
    private fun sync(maxBytes: Int = 48 * 1024) = CallLogSync(log, marks, { time.now }, time::later, maxBytes)
    private var sync = sync()
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
    private val key = ip.peerStaticKey
    private val peer = peerTag(key)

    private fun ask(since: Long = 0, limit: Int = 100): Envelope {
        sync.onRequest(ip.request(77) { callLogSyncRequest = CallLogSyncRequest.newBuilder().setSinceDateMs(since).setLimit(limit).build() })
        return ip.sent.last { it.inReplyTo == 77L }
    }

    private fun page(since: Long = 0, limit: Int = 100): CallLogPage = ask(since, limit).also { assertTrue(it.hasCallLogPage()) }.callLogPage
    private fun CallLogPage.ids() = entriesList.map { it.id }
    private fun FakeSession.pushed(): List<List<Long>> = sent.filter { it.hasCallLogPage() && it.inReplyTo == 0L }.map { it.callLogPage.ids() }
    private fun rows(n: Int, date: (Int) -> Long = { it * 1_000L }) = (1..n).forEach { log.add(Type.INCOMING, date(it)) }

    /** As the iPhone does: it asks on every new active session. */
    private fun open(s: FakeSession = ip) {
        sync.onActiveChanged(key, s)
        sync.onRequest(s.request(78) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() })
    }

    private fun close(s: FakeSession, next: FakeSession? = null) {
        s.isOpen = false
        sync.onClosed(s)
        if (next != null) open(next) else sync.onActiveChanged(key, null)
    }

    private fun ack(s: FakeSession = ip, i: Int = -1) =
        s.sent.filter { it.hasCallLogPage() && it.inReplyTo == 0L }.let { it[if (i < 0) it.lastIndex else i] }.let { sync.onResponse(s, s.ackFor(it)) }

    // ------------------------------------------------------------ pull

    @Test
    fun `the newest rows of the window, newest first`() {
        rows(5)
        assertEquals(listOf(5L, 4, 3, 2, 1), page().ids())
        assertFalse(page().hasMore)
        assertEquals("the window includes its edge", listOf(5L, 4, 3), page(since = 3_000).ids())
        assertFalse("older rows are not in the window", page(since = 3_000).hasMore)
        assertEquals(listOf(5L, 4), page(limit = 2).ids())
        assertTrue(page(limit = 2).hasMore)
        assertTrue(page(since = 3_000, limit = 2).hasMore)
        assertFalse(page(since = 4_000, limit = 2).hasMore)
        assertEquals(emptyList<Long>(), page(since = 6_000).ids())
    }

    @Test
    fun `an empty log is an empty page`() {
        assertEquals(CallLogPage.getDefaultInstance(), page())
    }

    @Test
    fun `rows of the same date are never split`() {
        rows(6) { if (it in 2..4) 2_000 else it * 1_000L } // 6 5 (4 3 2) 1
        assertEquals(listOf(6L, 5), page(limit = 3).ids())
        assertTrue(page(limit = 3).hasMore)
        assertEquals(listOf(6L, 5, 4, 3, 2), page(limit = 5).ids())
        assertEquals("more than the limit, if they are all there is", listOf(4L, 3, 2), log.run { remove(6); remove(5); page(limit = 2) }.ids())
        assertTrue(page(limit = 2).hasMore)
        assertFalse("the rest is outside", page(since = 2_000, limit = 2).hasMore)
    }

    @Test
    fun `limits are bounded`() {
        rows(1_300)
        assertEquals(CallLogSync.DEFAULT_LIMIT, page(limit = 0).entriesCount)
        assertEquals(200, page(limit = 200).entriesCount)
        assertEquals(1_000, page(limit = 5_000).entriesCount)
        assertEquals("uint32 above 2^31", 1_000, page(limit = -1).entriesCount)
        assertEquals(1_001, log.largest)
        assertEquals(Error.Code.INVALID_ARGUMENT, ask(since = -1).error.code)
    }

    @Test
    fun `pages are cut to their size between dates`() {
        repeat(3_000) { log.add(Type.OUTGOING, 1_700_000_000_000 + it / 3, address = "+" + "9".repeat(63), durationS = 99_999) }
        val p = page(limit = 1_000)
        assertTrue("${p.serializedSize}", p.serializedSize in 40_000..48 * 1024)
        assertTrue(p.hasMore)
        assertEquals("whole groups", 0, p.entriesCount % 3)
        assertTrue(Records.MAX_SIZE > p.serializedSize)
    }

    /** The iPhone can only widen its limit; random rows, compared with the definition. */
    @Test
    fun `random logs`() {
        val random = Random(1)
        repeat(300) {
            val fresh = FakeCallLog()
            val all = (1..random.nextInt(30)).map { i ->
                val date = random.nextInt(12).toLong()
                fresh.add(Type.INCOMING, date)
                i.toLong() to date
            }
            val since = random.nextInt(8).toLong()
            val limit = 1 + random.nextInt(12)
            val s = CallLogSync(fresh, marks, { 0 }, time::later, 60 + random.nextInt(400))
            ip.take()
            s.onRequest(ip.request(77) { callLogSyncRequest = CallLogSyncRequest.newBuilder().setSinceDateMs(since).setLimit(limit).build() })
            val p = ip.sent.single().callLogPage
            val window = all.filter { it.second >= since }.sortedWith(compareByDescending<Pair<Long, Long>> { it.second }.thenByDescending { it.first })
            assertEquals("a prefix", window.take(p.entriesCount).map { it.first }, p.ids())
            assertEquals(p.entriesCount < window.size, p.hasMore)
            if (window.isNotEmpty()) assertTrue(p.entriesCount > 0)
            if (p.hasMore) assertTrue("split", window[p.entriesCount].second != window[p.entriesCount - 1].second)
        }
    }

    @Test
    fun `without the permission the request is refused and pushes are silent`() {
        rows(2)
        log.denied = true
        assertEquals(Error.Code.PERMISSION_DENIED, ask().error.code)
        sync.onPaired(key)
        open()
        sync.onChanged()
        time.advance(10_000)
        assertEquals(emptyList<List<Long>>(), ip.pushed())
        log.denied = false
        sync.onChanged()
        time.advance(1_000)
        assertEquals("what was there before is pulled", emptyList<List<Long>>(), ip.pushed())
        log.add(Type.MISSED, 9_000)
        sync.onChanged()
        time.advance(1_000)
        assertEquals(listOf(listOf(3L)), ip.pushed())
    }

    // ------------------------------------------------------------ push

    @Test
    fun `new rows are pushed, with their SIM, and older ones are not`() {
        rows(3)
        sync.onPaired(key)
        open()
        assertEquals(emptyList<List<Long>>(), ip.pushed())
        log.add(Type.MISSED, 9_000, address = "", subscription = 2)
        sync.onChanged()
        time.advance(CallLogSync.MIN_GAP_MS)
        val e = ip.sent.single { it.inReplyTo == 0L }
        assertEquals(0L, e.inReplyTo)
        assertFalse(e.callLogPage.hasMore)
        assertEquals(
            CallLogEntry.newBuilder().setId(4).setType(Type.MISSED).setDateMs(9_000).setSubscriptionId(2).build(),
            e.callLogPage.entriesList.single(),
        )
        sync.onChanged()
        time.advance(5_000)
        assertEquals("once", 1, ip.pushed().size)
    }

    @Test
    fun `several new rows are one page, newest first, also when they were written in another order`() {
        sync.onPaired(key)
        open()
        log.add(Type.MISSED, 9_000)
        log.add(Type.INCOMING, 5_000) // a longer call, which began earlier
        log.add(Type.BLOCKED, 9_000)
        sync.onChanged()
        time.advance(1_000)
        assertEquals(listOf(listOf(3L, 1, 2)), ip.pushed())
    }

    @Test
    fun `it takes at most 5 seconds, and bursts of changes are looked at together`() {
        sync.onPaired(key)
        open()
        val looks = log.looks
        repeat(200) {
            sync.onChanged()
            time.advance(20)
        } // 4 s
        assertTrue("${log.looks - looks}", log.looks - looks <= 6)
        log.add(Type.MISSED, 9_000)
        sync.onChanged()
        time.advance(1_300)
        assertEquals(1, ip.pushed().size)
    }

    @Test
    fun `the end of a call is enough to look`() {
        sync.onPaired(key)
        open()
        sync.onCallEnded()
        time.advance(1_500)
        log.add(Type.OUTGOING, 9_000)
        time.advance(5_000)
        assertEquals(listOf(listOf(1L)), ip.pushed())
        assertEquals(0, time.waiting)
    }

    @Test
    fun `unconfirmed rows come again on the next session and confirmed ones do not`() {
        sync.onPaired(key)
        open()
        rows(1)
        sync.onChanged()
        time.advance(1_000)
        assertTrue(ack())
        assertEquals(1L, marks.map[peer])
        log.add(Type.MISSED, 2_000)
        sync.onChanged()
        time.advance(1_000)
        assertEquals(listOf(listOf(1L), listOf(2L)), ip.pushed())
        close(ip, ble)
        assertEquals(listOf(listOf(2L)), ble.pushed())
        assertTrue(ack(ble))
        assertEquals(2L, marks.map[peer])
        assertFalse("an answer to nothing", ack(ble))
    }

    /** A long call that ends while nobody is connected is older than what the next pull asks for. */
    @Test
    fun `rows that were written while the iPhone was away are pushed, also after a restart`() {
        sync.onPaired(key)
        open()
        log.add(Type.MISSED, 50_000)
        sync.onChanged()
        time.advance(1_000)
        ack()
        close(ip)
        log.add(Type.INCOMING, 1_000, durationS = 3_000)
        sync.onChanged()
        time.advance(1_000)
        sync = sync()
        open(ble)
        assertEquals(listOf(listOf(2L)), ble.pushed())
    }

    @Test
    fun `a page that was lost between two others comes again with what follows it`() {
        sync.onPaired(key)
        open(ble)
        rows(1)
        sync.onChanged()
        time.advance(2_000)
        open(ip)
        log.add(Type.MISSED, 2_000)
        sync.onChanged()
        time.advance(2_000)
        assertEquals(listOf(listOf(1L)), ble.pushed())
        assertEquals(listOf(listOf(2L)), ip.pushed())
        assertTrue(ack(ip))
        assertEquals("the first is not confirmed", 0L, marks.map[peer])
        ble.isOpen = false
        sync.onClosed(ble)
        assertEquals(listOf(listOf(2L), listOf(1L, 2L).reversed()), ip.pushed())
        assertTrue(ack(ip))
        assertEquals(2L, marks.map[peer])
    }

    @Test
    fun `confirmations out of order`() {
        sync.onPaired(key)
        open()
        repeat(3) {
            log.add(Type.MISSED, it.toLong())
            sync.onChanged()
            time.advance(2_000)
        }
        ack(i = 2)
        ack(i = 1)
        assertEquals(0L, marks.map[peer])
        ack(i = 0)
        assertEquals(3L, marks.map[peer])
    }

    @Test
    fun `an error counts as handled and a missing answer holds up nothing`() {
        sync.onPaired(key)
        open()
        rows(1)
        sync.onChanged()
        time.advance(2_000)
        val refusal = Envelope.newBuilder().setRequestId(1).setInReplyTo(ip.sent.last().requestId).setError(Error.getDefaultInstance()).build()
        assertTrue(sync.onResponse(ip, refusal))
        assertEquals(1L, marks.map[peer])
        repeat(CallLogSync.MAX_UNCONFIRMED + 20) {
            log.add(Type.MISSED, 5_000L + it)
            sync.onChanged()
            time.advance(2_000)
        }
        assertEquals(1 + CallLogSync.MAX_UNCONFIRMED + 20, ip.pushed().size)
        assertFalse("not waited for any more", ack(i = 1))
        close(ip, ble)
        assertEquals("all of them, up to ${CallLogSync.MAX_WAITING}", 84, ble.pushed().flatten().size)
    }

    @Test
    fun `after a long absence the newest rows come in pages`() {
        sync.onPaired(key)
        rows(1_000)
        open()
        assertEquals(listOf(50, 50, 50, 50), ip.pushed().map { it.size })
        assertEquals((801L..1_000L).toList(), ip.pushed().flatten().sorted())
        assertEquals(200, log.largest)
    }

    @Test
    fun `nothing goes to a phone that is not connected, or was not paired when the row came`() {
        sync.onPaired(key)
        sync.onChanged()
        time.advance(1_000)
        assertTrue(ip.sent.isEmpty())
        rows(1)
        open()
        assertEquals(1, ip.pushed().size)
        ack()
        sync.onUnpaired(key)
        assertNull(marks.map[peer])
        log.add(Type.MISSED, 2_000)
        sync.onChanged()
        time.advance(1_000)
        assertEquals(1, ip.pushed().size)
        sync.onPaired(key)
        open(ble)
        assertTrue(ble.pushed().isEmpty())
    }

    @Test
    fun `two phones have their own marks`() {
        val other = FakeSession()
        sync.onPaired(key)
        sync.onPaired(other.peerStaticKey)
        open()
        sync.onActiveChanged(other.peerStaticKey, other)
        sync.onRequest(other.request(78) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() })
        rows(1)
        sync.onChanged()
        time.advance(1_000)
        assertEquals(1 to 1, ip.pushed().size to other.pushed().size)
        ack()
        assertEquals(1L to 0L, marks.map[peer] to marks.map[peerTag(other.peerStaticKey)])
        assertFalse(sync.onResponse(FakeSession(), other.ackFor(other.sent.last())))
    }

    @Test
    fun `deleted rows whose ids are used again`() {
        sync.onPaired(key)
        open()
        rows(5)
        sync.onChanged()
        time.advance(1_000)
        ack()
        for (id in 3L..5L) log.remove(id)
        sync.onChanged()
        time.advance(2_000)
        assertEquals(2L, marks.map[peer])
        log.add(Type.MISSED, 9_000, id = 3)
        sync.onChanged()
        time.advance(2_000)
        assertEquals(listOf(3L), ip.pushed().last())
    }

    @Test
    fun `an unconfirmed row that is deleted and whose id is used again`() {
        sync.onPaired(key)
        open()
        rows(2)
        sync.onChanged()
        time.advance(1_000)
        log.remove(2)
        sync.onChanged()
        time.advance(2_000)
        log.add(Type.MISSED, 9_000, id = 2)
        sync.onChanged()
        time.advance(2_000)
        assertEquals(listOf(2L), ip.pushed().last())
    }

    @Test
    fun `pairing again without the permission forgets the old mark`() {
        sync.onPaired(key)
        rows(3)
        log.denied = true
        sync.onPaired(key)
        log.denied = false
        open()
        assertEquals(emptyList<List<Long>>(), ip.pushed())
    }

    @Test
    fun `a log that cannot be read is not an empty one`() {
        sync.onPaired(key)
        open()
        rows(3)
        sync.onChanged()
        time.advance(1_000)
        ack()
        log.broken = true
        sync.onChanged()
        try {
            time.advance(2_000)
        } catch (_: IllegalStateException) {
            // the caller's executor ends only this action
        }
        assertEquals(3L, marks.map[peer])
        log.broken = false
        log.add(Type.MISSED, 9_000)
        sync.onChanged()
        time.advance(2_000)
        assertEquals(listOf(4L), ip.pushed().last())
    }

    @Test
    fun `an iPhone that does not ask is not pushed to`() {
        sync.onActiveChanged(key, ip)
        rows(2)
        repeat(3) { sync.onCallEnded() }
        time.advance(60_000)
        assertEquals(emptyList<List<Long>>(), ip.pushed())
        page()
        assertEquals("what it has not been told of", listOf(listOf(2L, 1)), ip.pushed())
        close(ip)
        sync.onActiveChanged(key, ble)
        time.advance(60_000)
        assertEquals("not on the next session either", emptyList<List<Long>>(), ble.pushed())
    }
}
