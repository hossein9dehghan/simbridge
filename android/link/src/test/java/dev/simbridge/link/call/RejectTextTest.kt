package dev.simbridge.link.call

import dev.simbridge.link.FakeSender
import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.sendSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.RejectCall
import dev.simbridge.protocol.v1.SmsStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RejectTextTest {
    private val time = FakeTime()
    private val phone = FakePhone(time::later, {})
    private val calls = CallCenter(phone, { time.now }, { time.now }, time::later).also { phone.center = it }
    private val sender = FakeSender()
    private val outgoing = OutgoingSms(sender, File(tempDir(), "outgoing"))
    private val text = RejectText(calls, outgoing, phone::isEmergency, { time.now })
    private val ip = FakeSession()

    init {
        phone.start()
        outgoing.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun ring(number: String = "+15550100123", sim: Int = 2): String {
        phone.ring(sim, number)
        return calls.snapshot().callsList.last().callId
    }

    private fun reject(call: String, message: String = "Cannot talk", id: String = "m-1", s: FakeSession = ip): Envelope {
        text.onReject(s.request(5) { rejectCall = RejectCall.newBuilder().setCallId(call).setMessage(message).setClientMessageId(id).build() })
        return s.sent.last { it.inReplyTo == 5L }.also { time.advance(2_000) }
    }

    private fun status(id: String = "m-1") = ip.sent.last { it.hasSmsStatus() && it.smsStatus.clientMessageId == id }.smsStatus

    @Test
    fun `the caller gets it over the SIM he called`() {
        assertTrue(reject(ring()).hasAck())
        assertTrue(calls.snapshot().callsList.isEmpty())
        with(sender.sent.single()) { assertEquals(Triple("+15550100123", "Cannot talk", 2), Triple(address, body, subscription)) }
        assertEquals(SmsStatus.State.QUEUED, status().state)
    }

    @Test
    fun `without a text it is as before`() {
        assertTrue(reject(ring(), "", "").hasAck())
        assertTrue(sender.sent.isEmpty() && ip.sent.none { it.hasSmsStatus() })
    }

    @Test
    fun `half of it is nothing`() {
        val call = ring()
        assertEquals(Code.INVALID_ARGUMENT, reject(call, "", "m").error.code)
        assertEquals(Code.INVALID_ARGUMENT, reject(call, "x", "").error.code)
        assertEquals(Code.INVALID_ARGUMENT, reject(call, "x", "a b").error.code)
        assertEquals(Code.INVALID_ARGUMENT, reject(call, "x".repeat(1_601)).error.code)
        assertEquals("it still rings", 1, calls.snapshot().callsCount)
        assertEquals(Code.NOT_FOUND, reject("other").error.code)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun `a call that was answered meanwhile gets no text`() {
        val call = ring()
        phone.connect(0)
        assertEquals(Code.INVALID_ARGUMENT, reject(call).error.code)
        assertTrue(sender.sent.isEmpty() && ip.sent.none { it.hasSmsStatus() })
    }

    @Test
    fun `a repeat sends nothing more, and neither does SendSms with the id`() {
        val call = ring()
        text.onReject(ip.request(5) { rejectCall = RejectCall.newBuilder().setCallId(call).setMessage("a").setClientMessageId("m-1").build() })
        reject(call, "a")
        outgoing.handle(ip.request(9) { sendSms = sendSms(id = "m-1") })
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun `who gets none`() {
        for ((n, number) in listOf("", "12345", "112", "9119").withIndex()) {
            val id = "n-$n"
            assertTrue(number, reject(ring(number), id = id).hasAck())
            assertEquals(number, SmsStatus.State.FAILED to RejectText.NOT_SENT, status(id).run { state to errorCode })
        }
        assertTrue(sender.sent.isEmpty())
        outgoing.handle(ip.request(9) { sendSms = sendSms(id = "n-0") })
        assertTrue("its id is used up", sender.sent.isEmpty())
    }

    @Test
    fun `a call back after an emergency call gets none`() {
        val help = object : ServiceCall {
            override fun answer() = Unit
            override fun reject() = Unit
            override fun end() = Unit
            override fun hold() = Unit
            override fun unhold() = Unit
            override fun startTone(digit: Char) = Unit
            override fun stopTone() = Unit
            override fun setMuted(muted: Boolean) = Unit
            override fun toEar() = Unit
        }
        calls.onServiceCall(help, CallInfo(dev.simbridge.protocol.v1.CallState.State.RINGING, true, "+15550100321", 1, emergency = true))
        reject(calls.snapshot().callsList.single().callId)
        assertEquals(RejectText.NOT_SENT, status().errorCode)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun `not again and again`() {
        reject(ring(), id = "a")
        reject(ring(), id = "b")
        assertEquals(1, sender.sent.size)
        assertEquals(RejectText.NOT_SENT, status("b").errorCode)
        time.advance(RejectText.AGAIN_MS)
        reject(ring(), id = "c")
        assertEquals(2, sender.sent.size)
        repeat(40) { reject(ring("+1555020%04d".format(it)), id = "d-$it") }
        assertEquals(RejectText.A_DAY, sender.sent.size)
    }

    @Test
    fun `a text that cannot be sent is told`() {
        sender.sims = emptySet()
        reject(ring())
        assertEquals(RejectText.NOT_SENT, status().errorCode)
        sender.sims = setOf(1, 2)
        sender.failure = SecurityException()
        reject(ring("+15550100999"), id = "s")
        assertEquals(SmsStatus.State.FAILED, status("s").state)
    }
}
