package dev.simbridge.link.mirror

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.MirrorChange
import dev.simbridge.protocol.v1.MirrorRequest
import dev.simbridge.protocol.v1.MirrorState
import dev.simbridge.protocol.v1.MirrorState.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FakeChoice(override var on: Boolean = true, override var apps: Set<String> = setOf("chat", "bank"), override var codes: Set<String> = emptySet()) : MirrorChoice

class MirrorTest {
    private val time = FakeTime()
    private val choice = FakeChoice()
    private val desk = MirrorDesk(choice, "dev.simbridge", byteArrayOf(1), { time.now }, time::later) { app -> if (app == "chat") byteArrayOf(9) else ByteArray(9_000) }
    private val ip = FakeSession()
    private val peer = peerTag(ip.peerStaticKey)

    init {
        desk.onActiveChanged(ip.peerStaticKey, ip)
        desk.onAll(emptyList())
    }

    private fun seen(key: String = "k1", app: String = "chat", title: String = "Ann", text: String = "Hello", at: Long = 5) = Seen(key, app, "Name of $app", title, text, at)

    private fun ask(s: FakeSession = ip, stop: Boolean = false): MirrorState {
        desk.onRequest(s.request(5) { mirrorRequest = MirrorRequest.newBuilder().setStop(stop).build() })
        return s.sent.last { it.inReplyTo == 5L }.mirrorState
    }

    private fun FakeSession.pushed(): List<MirrorChange> = sent.filter { it.hasMirrorChange() }.map { it.mirrorChange }

    private fun show(seen: Seen) = MirrorRules.show(seen, choice, "dev.simbridge", { it }, { it })

    @Test
    fun `what is never for an iPhone`() {
        assertNotNull(show(seen()))
        for (bad in listOf(
            seen(app = "other"), seen(app = "android"), seen(title = " ", text = "\u0007"),
            Seen("k", "chat", "", "a", "b", 1, secret = true), Seen("k", "chat", "", "a", "b", 1, ongoing = true), Seen("k", "chat", "", "a", "b", 1, foregroundService = true),
            Seen("k", "chat", "", "a", "b", 1, groupSummary = true), Seen("k", "chat", "", "a", "b", 1, mine = false),
        ) + listOf("call", "transport", "service", "sys", "progress", "navigation").map { Seen("k", "chat", "", "a", "b", 1, category = it) }) assertNull(show(bad))
        choice.apps += setOf("dev.simbridge", "android")
        assertNull(show(seen(app = "dev.simbridge")))
        assertNull(show(seen(app = "android")))
        choice.on = false
        assertNull(show(seen()))
    }

    @Test
    fun `sizes and characters`() {
        with(show(seen(title = "t".repeat(500), text = "x\u0000y\n" + "😀".repeat(900)))!!) {
            assertEquals(120, title.length)
            assertTrue(text.length in 999..1_000 && text.startsWith("xy\n") && !text.last().isHighSurrogate())
        }
    }

    @Test
    fun `one-time codes are hidden unless the user allows them`() {
        for (code in listOf(
            "Your code is 123456", "G-845912 is your Google verification code.", "OTP: 4821", "کد ورود شما: ۱۲۳۴۵۶", "رمز پویا 78451236", "Ihr Bestätigungscode: 123 456", "验证码 889912",
            "Use 123-456 to log in", "PIN 5521",
        )) {
            with(show(seen(text = code))!!) { assertTrue(code, hidden && text.isEmpty() && title.isEmpty() && appName == "Name of chat") }
        }
        for (plain in listOf("See you at 1730", "Call +1 555 0100 123 456 789", "Invoice 12", "Dinner in the opinion of 4 people", "I spin 12345 times")) assertFalse(plain, show(seen(text = plain))!!.hidden)
        choice.codes = setOf("chat")
        assertFalse(show(seen(text = "Your code is 123456"))!!.hidden)
        assertTrue("what Android marks stays hidden", show(Seen("k", "chat", "", "a", "Your code is 123456", 1, sensitive = true))!!.hidden)
    }

    @Test
    fun `asked once, told of every change`() {
        desk.onPosted(seen())
        assertTrue("never asked", ip.sent.isEmpty())
        with(ask()) {
            assertEquals(State.ON to 2, state to apps)
            assertEquals("Hello", notificationsList.single().text)
        }
        time.advance(5_000)
        desk.onPosted(seen("k2", text = "new", at = 6))
        assertEquals("new", ip.pushed().single().postedList.single().text)
        desk.onPosted(seen("k2", text = "newer", at = 7))
        desk.onPosted(seen("k2", text = "newest", at = 8))
        assertEquals("one a second", 1, ip.pushed().size)
        time.advance(1_000)
        assertEquals(listOf("newest"), ip.pushed().last().postedList.map { it.text })
        time.advance(5_000)
        desk.onRemoved("k2")
        val key = ip.pushed()[0].postedList.single().key
        assertEquals(listOf(key), ip.pushed().last().removedList)
        desk.onRemoved("k2")
        desk.onRemoved("unknown")
        time.advance(5_000)
        assertEquals(3, ip.pushed().size)
        assertEquals("nothing waits", 0, time.waiting)
        ask(stop = true)
        desk.onPosted(seen("k3"))
        time.advance(5_000)
        assertEquals(3, ip.pushed().size)
    }

    @Test
    fun `it can become something that is not shown`() {
        ask()
        desk.onPosted(seen())
        time.advance(5_000)
        desk.onPosted(Seen("k1", "chat", "", "Ann", "Hello", 5, ongoing = true))
        assertEquals(1, ip.pushed().last().removedCount)
        assertTrue(ask().notificationsList.isEmpty())
    }

    @Test
    fun `keys say nothing and differ with every start`() {
        desk.onPosted(seen())
        val n = ask().notificationsList.single()
        assertFalse("k1" in n.key || "chat" in n.appId)
        val next = MirrorDesk(choice, "dev.simbridge", byteArrayOf(2), { time.now }, time::later) { null }
        next.onAll(listOf(seen()))
        next.onRequest(ip.request(6) { mirrorRequest = MirrorRequest.getDefaultInstance() })
        assertNotEquals(n.key, ip.sent.last { it.inReplyTo == 6L }.mirrorState.notificationsList.single().key)
    }

    @Test
    fun `switched off, or without Android's access`() {
        ask()
        desk.onPosted(seen())
        time.advance(2_000)
        choice.on = false
        desk.onAll(null)
        with(ip.pushed().last()) {
            assertEquals(State.OFF, state.state)
            assertEquals(1, removedCount)
        }
        assertEquals(0, ask().apps)
        choice.on = true
        time.advance(2_000)
        desk.onAll(null)
        assertEquals(State.NOT_ALLOWED, ip.pushed().last().state.state)
        time.advance(2_000)
        choice.apps = setOf("bank")
        desk.onAll(listOf(seen(), seen("b", app = "bank", text = "rent")))
        with(ip.pushed().last()) {
            assertEquals(State.ON to 1, state.run { state to apps })
            assertEquals(listOf("rent"), postedList.map { it.text })
        }
    }

    @Test
    fun `sizes of the transports`() {
        desk.onAll((1..100).map { seen("k$it", text = "y".repeat(900), at = it.toLong()) })
        val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
        with(ask(ble)) {
            assertTrue(serializedSize <= 12 * 1024 && notificationsCount in 9..13)
            assertEquals("the newest first", 100L, notificationsList.first().postedMs)
        }
        assertTrue(ask(ip).let { it.serializedSize <= 48 * 1024 && it.notificationsCount > 40 })
        time.advance(5_000)
        desk.onAll(null)
        time.advance(5_000)
        desk.onAll((1..100).map { seen("n$it", text = "z".repeat(900), at = it.toLong()) })
        time.advance(5_000)
        assertTrue(ip.pushed().all { it.serializedSize <= 14 * 1024 })
        assertEquals(100L, ip.pushed().last().postedList.last().postedMs)
    }

    @Test
    fun `icons of what was sent, to whom it was sent`() {
        desk.onPosted(seen())
        desk.onPosted(seen("b", app = "bank", text = "rent"))
        fun icon(id: String, of: String = peer) = desk.icons.open(of, FilePull.newBuilder().setAppId(id).build())
        val ids = ask().notificationsList.associate { it.appName to it.appId }
        assertEquals(1L, icon(ids.getValue("Name of chat"))!!.total)
        assertNull("too large", icon(ids.getValue("Name of bank")))
        assertNull(icon(ids.getValue("Name of chat"), "somebody"))
        assertNull(icon("chat"))
    }

    @Test
    fun `only the active session that asked`() {
        ask()
        val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
        desk.onActiveChanged(ip.peerStaticKey, ble)
        desk.onPosted(seen())
        time.advance(5_000)
        assertTrue((ip.pushed() + ble.pushed()).isEmpty())
        desk.onClosed(ip)
        assertEquals(1, ask(ble).notificationsCount)
    }
}
