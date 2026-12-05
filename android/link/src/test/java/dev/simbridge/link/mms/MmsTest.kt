package dev.simbridge.link.mms

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.harness.FakeMms
import dev.simbridge.link.mms.MmsRows.Address
import dev.simbridge.link.mms.MmsRows.Part
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.MmsMessage
import dev.simbridge.protocol.v1.MmsSyncRequest
import dev.simbridge.protocol.v1.SmsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MmsTest {
    private val time = FakeTime()
    private val store = FakeMms()
    private val marks = MapWatermarks()
    private var resent = 0
    private var sync = fresh()
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)

    private fun fresh() = MmsSync(store, marks, { time.now }, time::later, { resent++ })

    private fun ask(s: FakeSession = ip, since: Long = 0, before: Long = 0, limit: Int = 0): Envelope {
        sync.onRequest(s.request(5) { mmsSyncRequest = MmsSyncRequest.newBuilder().setSinceDateMs(since).setBeforeDateMs(before).setLimit(limit).build() })
        return s.sent.last { it.inReplyTo == 5L }
    }

    private fun FakeSession.pushed(): List<Envelope> = sent.filter { it.hasMmsPage() && it.inReplyTo == 0L }
    private fun FakeSession.ids() = pushed().flatMap { e -> e.mmsPage.messagesList.map { it.id } }
    private fun new(): Long = store.add().also { sync.onChanged(); time.advance(500) }

    @Test
    fun `pages go back in time and never split a date`() {
        repeat(10) { store.add(dateS = 100L + it / 2) }
        val first = ask(limit = 3).mmsPage
        assertEquals("3 would split the second", 2, first.messagesCount)
        assertTrue(first.hasMore)
        val second = ask(before = first.messagesList.last().dateMs, limit = 200).mmsPage
        assertEquals(8, second.messagesCount)
        assertFalse(second.hasMore)
        assertEquals(4, ask(since = 103_000).mmsPage.messagesCount)
        assertEquals(Code.INVALID_ARGUMENT, ask(since = -1).error.code)
        store.denied = true
        assertEquals(Code.PERMISSION_DENIED, ask().error.code)
    }

    @Test
    fun `a page fits the transport`() {
        repeat(20) { store.add(text = "x".repeat(3_000), dateS = it.toLong()) }
        assertTrue(ask(ble).mmsPage.let { it.serializedSize <= 12 * 1024 && it.messagesCount in 3..4 && it.hasMore })
        assertTrue(ask(ip).mmsPage.let { it.serializedSize <= 48 * 1024 && it.messagesCount > 10 })
        store.clear()
        store.add(text = "ض".repeat(4_000), parts = 30, dateS = 5, name = "n".repeat(120))
        with(ask(ble).mmsPage.messagesList.single()) {
            assertTrue(textCut && text.isEmpty() && partsCount == 10)
        }
    }

    @Test
    fun `new ones are pushed only where it was asked, and again until confirmed`() {
        sync.onPaired(ip.peerStaticKey)
        sync.onActiveChanged(ip.peerStaticKey, ip)
        val first = new()
        assertTrue("never asked", ip.pushed().isEmpty())
        ask()
        assertEquals(listOf(first), ip.ids())
        val second = new()
        assertEquals(listOf(first, second), ip.ids())
        assertTrue(sync.onResponse(ip, ip.ackFor(ip.pushed()[1])))
        assertEquals("the first is not confirmed", 0L, marks.map.values.single())
        sync.onClosed(ip)
        sync = fresh()
        sync.onActiveChanged(ble.peerStaticKey, ble)
        assertTrue(ble.pushed().isEmpty())
        ask(ble)
        assertEquals(listOf(first, second), ble.ids())
        ble.pushed().forEach { sync.onResponse(ble, ble.ackFor(it)) }
        assertEquals(second, marks.map.values.single())
        sync.onActiveChanged(ip.peerStaticKey, ip)
        ask()
        assertEquals("nothing twice", listOf(first, second), ip.ids())
        assertFalse(sync.onResponse(ip, Envelope.newBuilder().setInReplyTo(77).build()))
    }

    @Test
    fun `what a lost session did not confirm goes out again, in the same process`() {
        sync.onActiveChanged(ip.peerStaticKey, ip)
        ask()
        val first = new()
        val second = new()
        sync.onResponse(ip, ip.ackFor(ip.pushed()[0]))
        sync.onClosed(ip)
        sync.onActiveChanged(ble.peerStaticKey, ble)
        ask(ble)
        assertEquals(listOf(second), ble.ids())
        assertEquals(1, resent)
        assertTrue(first < second)
    }

    @Test
    fun `what was there before the pairing is pulled, not pushed`() {
        store.add()
        sync.onPaired(ip.peerStaticKey)
        sync.onActiveChanged(ip.peerStaticKey, ip)
        assertEquals(1, ask().mmsPage.messagesCount)
        assertTrue(ip.pushed().isEmpty())
        sync.onUnpaired(ip.peerStaticKey)
        assertTrue(marks.map.isEmpty())
    }

    @Test
    fun `its parts are waited for, but not for ever`() {
        sync.onActiveChanged(ip.peerStaticKey, ip)
        ask()
        val half = store.add(text = "", parts = 0)
        val next = store.add()
        sync.onChanged()
        time.advance(3_000)
        assertTrue(ip.pushed().isEmpty())
        store.complete(half)
        time.advance(2_000)
        assertEquals(listOf(half, next), ip.ids())
        assertEquals(1, ip.pushed().first().mmsPage.messagesList.single().partsCount)
        store.add(text = "", parts = 0)
        sync.onChanged()
        time.advance(15_000)
        assertEquals(3, ip.ids().size)
        assertEquals("and then nothing more happens", 0, time.waiting)
    }

    @Test
    fun `one that the phone has not fetched is only in pulls`() {
        sync.onActiveChanged(ip.peerStaticKey, ip)
        ask()
        store.add(downloaded = false)
        sync.onChanged()
        time.advance(20_000)
        assertTrue(ip.pushed().isEmpty())
        with(ask().mmsPage.messagesList.single()) { assertTrue(notDownloaded && partsCount == 0 && text.isEmpty()) }
    }

    @Test
    fun `deleted and reused ids`() {
        sync.onActiveChanged(ip.peerStaticKey, ip)
        ask()
        val a = new()
        sync.onResponse(ip, ip.ackFor(ip.pushed().single()))
        assertEquals(a, marks.map.values.single())
        store.clear()
        sync.onChanged()
        time.advance(500)
        new()
        assertEquals("the same number, another message", 2, ip.ids().size)
    }

    // --- Rows ---

    private fun row(box: Int = 1, addresses: List<Address>, own: List<String> = emptyList(), parts: List<Part> = listOf(Part(1, "text/plain", "", "hi", 2)), downloaded: Boolean = true): MmsMessage =
        MmsRows.message(3, 4, 1_700_000_000, box, true, 2, "s", downloaded, addresses, parts, own)

    private fun from(n: String) = Address(n, MmsRows.FROM)
    private fun to(n: String) = Address(n, MmsRows.TO)
    private fun cc(n: String) = Address(n, MmsRows.CC)

    @Test
    fun `who takes part`() {
        with(row(addresses = listOf(from("+1555"), to("insert-address-token")))) {
            assertEquals(Triple("+1555", emptyList<String>(), false), Triple(from, toList, group))
            assertEquals(1_700_000_000_000L, dateMs)
            assertEquals(SmsMessage.Box.INBOX, box)
        }
        val mine = "+989121234567"
        with(row(addresses = listOf(from("+15551112222"), to("09121234567"), cc("+15553334444")), own = listOf(mine))) {
            assertEquals(listOf("+15553334444"), toList)
            assertTrue(group)
        }
        with(row(addresses = listOf(from("+15551112222"), to("+15550009999")))) {
            assertTrue("the only recipient is this phone", toList.isEmpty() && !group)
        }
        with(row(addresses = listOf(from("+15551112222"), to("+15550009999"), to("+15553334444")))) {
            assertTrue(group)
            assertEquals("one of them is this phone, which one is not known", 2, toList.size)
        }
        with(row(box = 2, addresses = listOf(from("insert-address-token"), to("+1"), to("+2")), own = listOf(mine))) {
            assertEquals("", from)
            assertEquals(SmsMessage.Box.SENT, box)
            assertTrue(group)
        }
        assertFalse(row(box = 2, addresses = listOf(to("+1"))).group)
    }

    @Test
    fun `what is in it`() {
        val parts = listOf(
            Part(1, "application/smil", "", null, 9), Part(2, "text/plain", "", "one", 3), Part(3, "image/jpeg", "a.jpg", null, 70_000),
            Part(4, "text/plain", "", "two", 3), Part(5, "video/mp4", "b.mp4", null, 100),
        )
        with(row(addresses = emptyList(), parts = parts)) {
            assertEquals("one\ntwo", text)
            assertFalse(textCut)
            assertEquals(listOf(3L, 5L), partsList.map { it.id })
            assertEquals(listOf(true, false), partsList.map { it.thumbnail })
            assertEquals(70_000L, partsList[0].size)
        }
        with(row(addresses = emptyList(), parts = listOf(Part(2, "text/plain", "", "x".repeat(5_000), 5_000)))) {
            assertTrue(textCut && text.length == 4_000 && partsList.single().id == 2L)
        }
        with(row(addresses = listOf(from("+1")), downloaded = false)) { assertTrue(notDownloaded && text.isEmpty() && partsCount == 0 && from == "+1") }
    }

    @Test
    fun `a subject in its charset`() {
        val stored = String("سلام".toByteArray(), Charsets.ISO_8859_1)
        assertEquals("سلام", MmsRows.subject(stored, 106))
        assertEquals("abc", MmsRows.subject("abc", 0))
        assertEquals("already text", "سلام", MmsRows.subject("سلام", 106))
    }
}
