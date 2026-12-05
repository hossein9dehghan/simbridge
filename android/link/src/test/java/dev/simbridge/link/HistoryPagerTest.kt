package dev.simbridge.link

import dev.simbridge.link.sms.HistoryPager
import dev.simbridge.protocol.crypto.Records
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SmsHistoryPage
import dev.simbridge.protocol.v1.SmsHistoryRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class HistoryPagerTest {
    private val store = FakeStore()

    private fun page(limit: Int = 0, before: Long = 0, thread: Long = 0, maxBytes: Int = HistoryPager.MAX_BYTES): SmsHistoryPage? =
        HistoryPager(store, maxBytes).page(
            SmsHistoryRequest.newBuilder().setThreadId(thread).setBeforeDateMs(before).setLimit(limit).build(),
        )

    /** Pages through everything the way the iPhone does. */
    private fun all(limit: Int, maxBytes: Int = HistoryPager.MAX_BYTES): List<Long> {
        val ids = ArrayList<Long>()
        var before = 0L
        while (true) {
            val p = checkNotNull(page(limit, before, maxBytes = maxBytes))
            ids += p.messagesList.map { it.id }
            if (!p.hasMore) return ids
            assertTrue("a page with has_more must not be empty", p.messagesCount > 0)
            before = p.messagesList.last().dateMs
        }
    }

    @Test
    fun `newest first with limit and has_more`() {
        store.rows += (1L..10L).map { sms(it) }
        val p = page(3)!!
        assertEquals(listOf(10L, 9L, 8L), p.messagesList.map { it.id })
        assertTrue(p.hasMore)
        assertFalse(page(10)!!.hasMore)
        assertEquals(listOf(2L, 1L), page(5, before = 3000)!!.messagesList.map { it.id })
        assertEquals(0, page(5, before = 1000)!!.messagesCount)
    }

    @Test
    fun `thread filter`() {
        store.rows += listOf(sms(1, thread = 1), sms(2, thread = 2), sms(3, thread = 1))
        assertEquals(listOf(3L, 1L), page(5, thread = 1)!!.messagesList.map { it.id })
    }

    @Test
    fun `default and maximum limits`() {
        store.rows += (1L..300L).map { sms(it) }
        assertEquals(50, page(0)!!.messagesCount)
        assertEquals(200, page(1000)!!.messagesCount)
        assertEquals("uint32 above the signed range", 200, page(-1)!!.messagesCount)
    }

    @Test
    fun `invalid requests`() {
        assertNull(page(thread = -1))
        assertNull(page(before = -1))
        assertNotNull(page())
    }

    @Test
    fun `equal dates are never split`() {
        store.rows += listOf(sms(1, 10), sms(2, 20), sms(3, 20), sms(4, 30))
        val p = page(2)!! // 4 and one of the two would split the pair
        assertEquals(listOf(4L), p.messagesList.map { it.id })
        assertTrue(p.hasMore)
        // A group larger than the limit is sent whole.
        val g = page(1, before = 30)!!
        assertEquals(listOf(3L, 2L), g.messagesList.map { it.id })
        assertTrue(g.hasMore)
        store.rows.removeAll { it.id == 1L }
        assertFalse(page(1, before = 30)!!.hasMore)
    }

    @Test
    fun `a page fits in one GATT message`() {
        store.rows += (1L..200L).map { sms(it, body = "پ".repeat(335)) } // five parts of 67 characters
        var before = 0L
        var pages = 0
        while (true) {
            val p = HistoryPager(store).page(SmsHistoryRequest.newBuilder().setLimit(200).setBeforeDateMs(before).build())!!
            val envelope = Envelope.newBuilder().setRequestId(Long.MAX_VALUE).setInReplyTo(Long.MAX_VALUE).setSmsHistoryPage(p).build()
            assertTrue(envelope.serializedSize + Records.OVERHEAD <= 64 * 1024)
            assertTrue("pages are not needlessly small", !p.hasMore || p.serializedSize > 40 * 1024)
            pages++
            if (!p.hasMore) break
            before = p.messagesList.last().dateMs
        }
        assertEquals(3, pages)
    }

    @Test
    fun `byte limit cuts at a date boundary and makes progress`() {
        store.rows += (1L..20L).map { sms(it, body = "x".repeat(1000)) }
        val p = page(20, maxBytes = 5_000)!!
        assertTrue(p.messagesCount in 3..5)
        assertTrue(p.hasMore)
        assertEquals(1, page(20, maxBytes = 10)!!.messagesCount)
        assertEquals((20L downTo 1L).toList(), all(20, maxBytes = 5_000))
    }

    @Test
    fun `paging loses and repeats nothing`() {
        val rnd = Random(5)
        repeat(200) {
            store.rows.clear()
            val n = 1 + rnd.nextInt(60)
            for (i in 1..n) store.rows += sms(i.toLong(), 1L + rnd.nextInt(15), body = "y".repeat(rnd.nextInt(300)))
            val expected = store.history(0, 0, 1000).map { it.id }
            assertEquals(expected, all(1 + rnd.nextInt(8), maxBytes = 500 + rnd.nextInt(2000)))
        }
    }
}
