package dev.simbridge.link.scheduled

import dev.simbridge.link.FakeSender
import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.sendSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.ScheduleSms
import dev.simbridge.protocol.v1.ScheduledRequest
import dev.simbridge.protocol.v1.ScheduledRequest.Action
import dev.simbridge.protocol.v1.ScheduledSms.State
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.SmsStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScheduledDeskTest {
    private val time = FakeTime(1_800_000_000_000)
    private val dir = tempDir()
    private val sender = FakeSender()
    private val alarm = object : SendAlarm {
        override var exact = true
        var at: Long? = null
        override fun set(atMs: Long?) {
            at = atMs
        }
    }
    private lateinit var outgoing: OutgoingSms
    private lateinit var desk: ScheduledDesk
    private val ip = FakeSession()

    init {
        start()
    }

    private fun start() {
        outgoing = OutgoingSms(sender, File(dir, "outgoing"))
        desk = ScheduledDesk(outgoing, alarm, AtomicTextFile(File(dir, "scheduled")), { time.now }, { time.now }, time::later)
        active(ip)
        desk.onTime()
    }

    private fun active(s: FakeSession) {
        desk.onActiveChanged(s.peerStaticKey, s)
        outgoing.onActiveChanged(s.peerStaticKey, s)
    }

    private fun schedule(inMs: Long = 3_600_000, sms: SendSms = sendSms(), late: Int = 0, s: FakeSession = ip): Envelope {
        desk.onRequest(s.request(5) { scheduleSms = ScheduleSms.newBuilder().setSms(sms).setSendAtMs(time.now + inMs).setMaxLateS(late).build() })
        return s.sent.last { it.inReplyTo == 5L }
    }

    private fun ask(action: Action, id: String = "", s: FakeSession = ip): Envelope {
        desk.onRequest(s.request(6) { scheduledRequest = ScheduledRequest.newBuilder().setAction(action).setClientMessageId(id).build() })
        return s.sent.last { it.inReplyTo == 6L }
    }

    private fun states(s: FakeSession = ip) = ask(Action.GET, s = s).scheduledList.messagesList.associate { it.clientMessageId to it.state }
    private fun FakeSession.pushed() = sent.filter { it.hasScheduledList() && it.inReplyTo == 0L }.map { it.scheduledList }

    /** As the alarm would. */
    private fun ring() {
        alarm.at?.let { if (it > time.now) time.now = it }
        desk.onTime()
    }

    @Test
    fun `sent when its time comes, and SmsStatus goes on from there`() {
        with(schedule().scheduledList.messagesList.single()) {
            assertEquals(State.WAITING, state)
            assertEquals("hello", body)
        }
        assertEquals(time.now + 3_600_000, alarm.at)
        desk.onTime()
        assertTrue("too soon", sender.sent.isEmpty())
        ring()
        assertEquals("hello" to "+15550100", sender.sent.single().let { it.body to it.address })
        assertEquals(State.HANDED_OVER, ip.pushed().last().messagesList.single().state)
        assertEquals("no text after that", "", ip.pushed().last().messagesList.single().body)
        assertEquals(SmsStatus.State.QUEUED, ip.sent.last { it.hasSmsStatus() }.smsStatus.state)
        assertEquals(null, alarm.at)
        ring()
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun `one id is one message, whichever way it comes`() {
        schedule()
        assertEquals(State.WAITING, schedule(inMs = 10, sms = sendSms(body = "other")).scheduledList.messagesList.single().state)
        assertEquals("hello", ask(Action.GET).scheduledList.messagesList.single().body)
        ring()
        outgoing.handle(ip.request(7) { sendSms = sendSms() })
        assertEquals(1, sender.sent.size)
        assertEquals(State.HANDED_OVER, schedule().scheduledList.messagesList.single().state)
        // Sent at once first, then scheduled.
        outgoing.handle(ip.request(8) { sendSms = sendSms(id = "direct") })
        assertEquals(State.HANDED_OVER, schedule(sms = sendSms(id = "direct")).scheduledList.messagesList.single().state)
        ring()
        assertEquals(2, sender.sent.size)
    }

    @Test
    fun `it survives a new process, also one between sending and noting`() {
        schedule()
        start()
        assertEquals(State.WAITING, states().getValue("c-1"))
        assertEquals(time.now + 3_600_000, alarm.at)
        val before = File(dir, "scheduled").readText()
        ring()
        File(dir, "scheduled").writeText(before) // as if it had died before
        start()
        assertEquals("not twice", 1, sender.sent.size)
        assertEquals(State.HANDED_OVER, states().getValue("c-1"))
    }

    @Test
    fun `nothing of a message is on disk when it is over`() {
        schedule(sms = sendSms(body = "SECRET-TEXT", address = "+15557654321"))
        fun disk() = dir.listFiles()!!.joinToString { f -> f.readText() + f.readLines().joinToString { l -> l.split('\t').joinToString { p -> runCatching { String(java.util.Base64.getUrlDecoder().decode(p)) }.getOrDefault("") } } }
        assertTrue("SECRET-TEXT" in disk())
        ring()
        assertFalse("SECRET-TEXT" in disk() || "5557654321" in disk())
    }

    @Test
    fun `late is sent only so late`() {
        schedule(inMs = 1_000, sms = sendSms("a"), late = 60)
        schedule(inMs = 1_000, sms = sendSms("b"))
        time.now += 1_000 + 61_000
        start()
        assertEquals(mapOf("a" to State.MISSED, "b" to State.HANDED_OVER), states())
        schedule(inMs = 1_000, sms = sendSms("c"), late = 60)
        alarm.exact = false
        assertTrue(ask(Action.GET).scheduledList.inexact)
        time.now += 1_000 + 600_000
        desk.onTime()
        assertEquals("Android may be late by itself", State.HANDED_OVER, states().getValue("c"))
    }

    @Test
    fun `cancelling`() {
        schedule()
        assertEquals(State.CANCELLED, ask(Action.CANCEL, "c-1").scheduledList.messagesList.single().state)
        assertEquals(null, alarm.at)
        time.now += 4_000_000
        desk.onTime()
        assertTrue(sender.sent.isEmpty())
        assertEquals(Code.NOT_FOUND, ask(Action.CANCEL, "x").error.code)
        schedule(sms = sendSms("d"))
        ring()
        assertEquals("too late", State.HANDED_OVER, ask(Action.CANCEL, "d").scheduledList.messagesList.single { it.clientMessageId == "d" }.state)
        time.now += ScheduledDesk.KEEP_MS
        desk.onTime()
        assertTrue(states().isEmpty())
        assertEquals(Code.INVALID_ARGUMENT, ask(Action.ACTION_UNSPECIFIED).error.code)
    }

    @Test
    fun `checked like SendSms, and its time too`() {
        for (bad in listOf(sendSms(id = "a b"), sendSms(address = "x"), sendSms(body = ""), sendSms(subscription = -1))) assertEquals(Code.INVALID_ARGUMENT, schedule(sms = bad).error.code)
        assertEquals(Code.NOT_FOUND, schedule(sms = sendSms(subscription = 9)).error.code)
        sender.resolveFailure = SecurityException()
        assertEquals(Code.PERMISSION_DENIED, schedule().error.code)
        sender.resolveFailure = null
        assertEquals(Code.INVALID_ARGUMENT, schedule(inMs = -61_000).error.code)
        assertEquals(Code.INVALID_ARGUMENT, schedule(inMs = ScheduledDesk.AHEAD_MS + 1).error.code)
        assertEquals(Code.INVALID_ARGUMENT, schedule(late = 86_401).error.code)
        assertTrue(schedule(inMs = -59_000).hasScheduledList())
        assertTrue(sender.sent.isEmpty())
        desk.onTime()
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun limits() {
        repeat(ScheduledDesk.MAX_WAITING) { assertTrue(schedule(sms = sendSms("i-$it")).hasScheduledList()) }
        assertEquals(Code.BUSY, schedule(sms = sendSms("one-more")).error.code)
        val other = FakeSession()
        active(other)
        assertTrue("each iPhone its own", schedule(s = other, sms = sendSms("i-1")).hasScheduledList())
        assertEquals(setOf("i-1"), states(other).keys)
        val long = FakeSession()
        var n = 0
        while (schedule(s = long, sms = sendSms("l-${n}", body = "ض".repeat(1_600))).hasScheduledList()) n++
        assertTrue("$n", n in 8..14)
        assertTrue(ask(Action.GET, s = long).serializedSize < 60_000)
    }

    @Test
    fun `without a SIM or permission at that time`() {
        schedule()
        sender.sims = emptySet()
        ring()
        assertEquals(State.FAILED, states().getValue("c-1"))
    }

    @Test
    fun `only a session that asked is told, and unpairing forgets`() {
        schedule()
        val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
        active(ble)
        ring()
        assertTrue((ip.pushed() + ble.pushed()).isEmpty())
        schedule(sms = sendSms("z"), s = ble)
        desk.onUnpaired(ip.peerStaticKey)
        assertEquals(null, alarm.at)
        assertEquals(0, desk.waiting)
        start()
        assertTrue(states().isEmpty())
    }
}
