package dev.simbridge.link

import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.SmsStatus
import dev.simbridge.protocol.v1.SmsStatus.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class OutgoingSmsTest {
    private val dir = tempDir()
    private val file = File(dir, "outgoing")
    private val sender = FakeSender()
    private var outgoing = OutgoingSms(sender, file)
    private val ip = FakeSession(TransportKind.TCP)
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)

    init {
        outgoing.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun handle(sms: SendSms, on: FakeSession = ip, id: Long = 1) = outgoing.handle(on.request(id) { sendSms = sms })

    private fun FakeSession.statuses(): List<SmsStatus> = sent.filter { it.hasSmsStatus() }.map { it.smsStatus }

    private fun FakeSession.errorCode(): Error.Code = sent.single { it.hasError() }.error.code

    private fun restart() {
        outgoing = OutgoingSms(sender, file)
    }

    private fun FakeSession.ackLast() = outgoing.onResponse(this, ackFor(sent.last { it.hasSmsStatus() }))

    @Test
    fun `sends once, acks and reports every state`() {
        sender.parts = 2
        handle(sendSms(subscription = 2), id = 77)
        val s = sender.sent.single()
        assertEquals("+15550100|hello|2", "${s.address}|${s.body}|${s.subscription}")
        assertEquals(77, ip.sent.first { it.hasAck() }.inReplyTo)
        outgoing.onPartSent(s.token, 0, 0, 900)
        assertEquals(listOf(State.QUEUED), ip.statuses().map { it.state })
        outgoing.onPartSent(s.token, 0, 0, null)
        assertEquals("a repeated result is not a second part", 1, ip.statuses().size)
        outgoing.onPartSent(s.token, 1, 0, null)
        outgoing.onPartDelivered(s.token, 0, false)
        outgoing.onPartDelivered(s.token, 0, true)
        outgoing.onPartDelivered(s.token, 1, true)
        assertEquals(listOf(State.QUEUED, State.SENT, State.DELIVERED), ip.statuses().map { it.state })
        assertEquals(900, ip.statuses().last().messageId)
        assertEquals("c-1", ip.statuses().last().clientMessageId)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun `one failed part fails the message for good`() {
        sender.parts = 2
        handle(sendSms())
        val t = sender.sent.single().token
        outgoing.onPartSent(t, 0, 4, null)
        outgoing.onPartSent(t, 1, 0, null)
        outgoing.onPartSent(t, 0, 0, null)
        outgoing.onPartDelivered(t, 0, true)
        outgoing.onPartDelivered(t, 1, true)
        assertEquals(listOf(State.QUEUED, State.FAILED), ip.statuses().map { it.state })
        assertEquals(4, ip.statuses().last().errorCode)
    }

    @Test
    fun `a late error does not take back a sent or delivered message`() {
        handle(sendSms())
        val t = sender.sent.single().token
        outgoing.onPartSent(t, 0, 0, null)
        outgoing.onPartSent(t, 0, 4, null)
        outgoing.onPartDelivered(t, 0, true)
        outgoing.onPartSent(t, 0, 4, null)
        assertEquals(listOf(State.QUEUED, State.SENT, State.DELIVERED), ip.statuses().map { it.state })
        assertEquals(0, ip.statuses().last().errorCode)
    }

    @Test
    fun `delivery before the sent result is not undone by it`() {
        handle(sendSms())
        val t = sender.sent.single().token
        outgoing.onPartDelivered(t, 0, true)
        outgoing.onPartSent(t, 0, 0, null)
        assertEquals(State.DELIVERED, ip.statuses().last().state)
    }

    @Test
    fun `a repeated request is never sent twice, also after a restart`() {
        handle(sendSms())
        handle(sendSms(), id = 2)
        assertEquals(1, sender.sent.size)
        assertEquals(listOf(1L, 2L), ip.sent.filter { it.hasAck() }.map { it.inReplyTo })
        assertEquals(2, ip.statuses().size)
        outgoing.onPartSent(sender.sent[0].token, 0, 0, null)
        restart()
        outgoing.onActiveChanged(ip.peerStaticKey, ip)
        handle(sendSms(body = "something else"), id = 3)
        assertEquals(1, sender.sent.size)
        assertEquals(State.SENT, ip.statuses().last().state)
    }

    @Test
    fun `the id is on disk before the message leaves`() {
        sender.beforeSend = { assertTrue("c-1" in file.readText()) }
        handle(sendSms())
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun `if the id cannot be stored nothing is sent and a retry works`() {
        file.delete()
        assertTrue(file.mkdirs() && File(file, "x").createNewFile()) // a directory in the way
        assertThrows(IOException::class.java) { handle(sendSms()) }
        assertTrue(sender.sent.isEmpty())
        file.deleteRecursively()
        handle(sendSms(), id = 2)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun `the file holds neither number nor text`() {
        handle(sendSms(address = "+15550123", body = "topsecret"))
        assertFalse("5550123" in file.readText())
        assertFalse("topsecret" in file.readText())
    }

    @Test
    fun `ids of different phones do not collide`() {
        val other = FakeSession()
        outgoing.onActiveChanged(other.peerStaticKey, other)
        handle(sendSms())
        handle(sendSms(), other)
        assertEquals(2, sender.sent.size)
        outgoing.onPartSent(sender.sent[1].token, 0, 0, null)
        assertEquals(State.SENT, other.statuses().last().state)
        assertEquals(State.QUEUED, ip.statuses().last().state)
    }

    @Test
    fun `bad requests are refused without sending`() {
        val bad = listOf(
            sendSms(id = ""), sendSms(id = "a b"), sendSms(id = "a\tb"), sendSms(id = "a\nb"), sendSms(id = "x".repeat(65)),
            sendSms(address = ""), sendSms(address = "abc"), sendSms(address = "+"), sendSms(address = "1;2"), sendSms(address = "1\n2"),
            sendSms(address = "1".repeat(50)), sendSms(address = "++1"), sendSms(address = "a@b.c"),
            sendSms(body = ""), sendSms(body = "x".repeat(OutgoingSms.MAX_BODY + 1)), sendSms(subscription = -1),
        )
        for (b in bad) {
            val s = FakeSession()
            handle(b, s)
            assertEquals(Error.Code.INVALID_ARGUMENT, s.errorCode())
        }
        assertTrue(sender.sent.isEmpty())
        for (ok in listOf("+98 912 000 0000", "1000", "*123#", "(555) 010-0000")) assertTrue(OutgoingSms.validAddress(ok))
        sender.parts = OutgoingSms.MAX_PARTS + 1
        val s = FakeSession()
        handle(sendSms(), s)
        assertEquals(Error.Code.INVALID_ARGUMENT, s.errorCode())
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun `errors never repeat user data`() {
        for (b in listOf(sendSms(address = "+1555x"), sendSms(id = "bad id"), sendSms(body = ""))) handle(b)
        for (e in ip.sent) assertFalse(e.error.detail.contains(Regex("1555|bad id|hello")))
    }

    @Test
    fun `unknown SIM and missing permissions`() {
        handle(sendSms(subscription = 9))
        assertEquals(Error.Code.NOT_FOUND, ip.errorCode())
        ip.take()
        sender.resolveFailure = SecurityException()
        handle(sendSms())
        assertEquals(Error.Code.PERMISSION_DENIED, ip.errorCode())
        ip.take()
        sender.resolveFailure = null
        sender.failure = SecurityException()
        handle(sendSms())
        assertEquals(Error.Code.PERMISSION_DENIED, ip.errorCode())
        sender.failure = null
        handle(sendSms(), id = 2)
        assertEquals("after the permission was granted the same id works", 1, sender.sent.size)
    }

    @Test
    fun `an unexpected failure counts as maybe sent`() {
        sender.failure = IllegalStateException()
        handle(sendSms())
        assertEquals(State.FAILED, ip.statuses().last().state)
        assertEquals(1, ip.sent.count { it.hasAck() })
        sender.failure = null
        handle(sendSms(), id = 2)
        assertTrue(sender.sent.isEmpty())
        assertEquals(State.FAILED, ip.statuses().last().state)
    }

    @Test
    fun `status goes to the active session, replies to the asking one`() {
        handle(sendSms(), ble)
        assertEquals(1, ble.sent.size)
        assertTrue(ble.sent.single().hasAck())
        assertEquals(1, ip.statuses().size)
    }

    @Test
    fun `unconfirmed status moves to the new active session, confirmed does not`() {
        handle(sendSms())
        outgoing.onPartSent(sender.sent[0].token, 0, 0, null)
        handle(sendSms(id = "c-2"), id = 2)
        assertTrue(ip.ackLast()) // c-2 QUEUED
        assertFalse("an Ack counts once", ip.ackLast())
        ip.isOpen = false
        outgoing.onClosed(ip)
        outgoing.onActiveChanged(ip.peerStaticKey, ble)
        val moved = ble.statuses().single()
        assertEquals("c-1 ${State.SENT}", "${moved.clientMessageId} ${moved.state}")
        assertTrue(ble.ackLast())
        restart()
        val later = FakeSession(TransportKind.TCP, ip.peerStaticKey)
        outgoing.onActiveChanged(ip.peerStaticKey, later)
        assertTrue(later.sent.isEmpty())
    }

    @Test
    fun `an ack of an older state does not confirm the newer one`() {
        handle(sendSms())
        val queued = ip.sent.last { it.hasSmsStatus() }
        outgoing.onPartSent(sender.sent[0].token, 0, 0, null)
        assertTrue(outgoing.onResponse(ip, ip.ackFor(queued)))
        ip.isOpen = false
        outgoing.onClosed(ip)
        outgoing.onActiveChanged(ip.peerStaticKey, ble)
        assertEquals(State.SENT, ble.statuses().single().state)
    }

    @Test
    fun `IP taking over does not repeat what BLE may confirm, BLE closing does`() {
        outgoing.onActiveChanged(ip.peerStaticKey, ble)
        handle(sendSms(), ble)
        outgoing.onActiveChanged(ip.peerStaticKey, ip)
        assertTrue(ip.statuses().isEmpty())
        ble.isOpen = false
        outgoing.onClosed(ble)
        assertEquals(1, ip.statuses().size)
    }

    @Test
    fun `status changes while away are reported on connection, also after a restart`() {
        handle(sendSms())
        ip.ackLast()
        outgoing.onClosed(ip)
        outgoing.onActiveChanged(ip.peerStaticKey, null)
        outgoing.onPartSent(sender.sent[0].token, 0, 0, null)
        assertEquals(1, ip.statuses().size)
        restart()
        outgoing.onActiveChanged(ip.peerStaticKey, ble)
        assertEquals(State.SENT, ble.statuses().single().state)
    }

    @Test
    fun `results of an earlier run are matched and tokens never reused`() {
        sender.parts = 2
        handle(sendSms())
        val t = sender.sent[0].token
        outgoing.onPartSent(t, 0, 0, null)
        restart()
        outgoing.onActiveChanged(ip.peerStaticKey, ip)
        outgoing.onPartSent(t, 1, 0, null)
        assertEquals(State.SENT, ip.statuses().last().state)
        outgoing.onUnpaired(ip.peerStaticKey)
        restart()
        handle(sendSms(id = "new"))
        assertTrue(sender.sent.last().token > t)
    }

    @Test
    fun `unknown tokens and parts are ignored`() {
        handle(sendSms())
        val t = sender.sent[0].token
        outgoing.onPartSent(t + 5, 0, 0, null)
        outgoing.onPartSent(t, 1, 0, null)
        outgoing.onPartSent(t, -1, 3, null)
        outgoing.onPartDelivered(t, 7, true)
        assertEquals(1, ip.statuses().size)
    }

    @Test
    fun `unpairing forgets, and the log is bounded`() {
        outgoing = OutgoingSms(sender, file, maxEntries = 3)
        repeat(5) { handle(sendSms(id = "n-$it")) }
        assertEquals(2 + 3, file.readLines().size)
        outgoing.onUnpaired(ip.peerStaticKey)
        assertEquals(2, file.readLines().size)
    }

    @Test
    fun `a damaged log is tolerated`() {
        file.writeText("simbridge-outgoing-1\n7\ngarbage\n1\tp\tid\tx\t-\t-\t1\t0\t0\t0\n")
        restart()
        handle(sendSms())
        assertEquals(7, sender.sent.single().token)
        file.writeText("other\n")
        restart()
        handle(sendSms())
        assertEquals(2, sender.sent.size)
    }

    @Test
    fun `responses to something else are not claimed`() {
        assertFalse(outgoing.onResponse(ip, Envelope.newBuilder().setInReplyTo(5).build()))
    }
}
