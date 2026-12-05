package dev.simbridge.link.call

import dev.simbridge.link.FakeSession
import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.AnswerCall
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.EndReason
import dev.simbridge.protocol.v1.CallState.Hold
import dev.simbridge.protocol.v1.CallState.State
import dev.simbridge.protocol.v1.EndCall
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.HoldCall
import dev.simbridge.protocol.v1.MoveCall
import dev.simbridge.protocol.v1.PlaceCall
import dev.simbridge.protocol.v1.RejectCall
import dev.simbridge.protocol.v1.SendDtmf
import dev.simbridge.protocol.v1.SetMuted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val A = "+15550100"
private const val B = "+15550199000"

/** The rules of calls.md on an invented phone, with a clock that only [pass] moves. */
class CallCenterTest {
    private val todo = ArrayList<Pair<Long, () -> Unit>>()
    private var now = 1_000L
    private val log = ArrayList<String>()
    private val phone = FakePhone(after = ::later, out = { log += it }, wallClockMs = { now })
    private var ids = 0
    private val told = ArrayList<CallState>()
    private val uplink = ArrayList<Pair<String, Boolean>>()
    private val center = CallCenter(phone, { now }, { 1_000_000 + now }, ::later, { id, on -> uplink += id to on }) { "call-${++ids}" }.also {
        phone.center = it
        it.onChanged = told::add
    }
    private val session = FakeSession()

    init {
        phone.start()
    }

    private fun later(ms: Long, action: () -> Unit) {
        todo += (now + ms) to action
    }

    private fun pass(ms: Long) {
        val end = now + ms
        while (true) {
            val next = todo.filter { it.first <= end }.minByOrNull { it.first } ?: break
            todo.remove(next)
            now = maxOf(now, next.first)
            next.second()
        }
        now = end
    }

    /** Null: Ack. */
    private fun ask(session: FakeSession = this.session, handler: (LinkRequest) -> Unit, build: Envelope.Builder.() -> Unit): Code? {
        session.sent.clear()
        handler(session.request(build = build))
        val reply = session.sent.single()
        return if (reply.hasAck()) null else reply.error.code
    }

    private fun answer(id: String) = ask(handler = center::answer) { setAnswerCall(AnswerCall.newBuilder().setCallId(id).build()) }
    private fun answerHolding(id: String) = ask(handler = center::answer) { setAnswerCall(AnswerCall.newBuilder().setCallId(id).setHoldOthers(true)) }
    private fun hold(id: String, held: Boolean) = ask(handler = center::hold) { setHoldCall(HoldCall.newBuilder().setCallId(id).setHeld(held)) }
    private fun holds() = center.snapshot().callsList.map { it.hold }
    private fun reject(id: String) = ask(handler = center::reject) { setRejectCall(RejectCall.newBuilder().setCallId(id).build()) }
    private fun end(id: String) = ask(handler = center::end) { setEndCall(EndCall.newBuilder().setCallId(id).build()) }
    private fun mute(id: String, on: Boolean) = ask(handler = center::setMuted) { setSetMuted(SetMuted.newBuilder().setCallId(id).setMuted(on)) }
    private fun dtmf(id: String, digits: String) = ask(handler = center::sendDtmf) { setSendDtmf(SendDtmf.newBuilder().setCallId(id).setDigits(digits)) }
    private fun place(address: String = B, sim: Int = 0, id: String = "uuid-1", on: FakeSession = session) =
        ask(on, center::place) { setPlaceCall(PlaceCall.newBuilder().setAddress(address).setSubscriptionId(sim).setClientCallId(id)) }

    /** What can be done with a call may change without its state. */
    private fun states(id: String) = told.filter { it.callId == id }.map { it.state }.let { all -> all.filterIndexed { i, state -> i == 0 || all[i - 1] != state } }
    private fun last(id: String) = told.last { it.callId == id }
    private fun live() = center.snapshot().callsList.map { it.callId }
    private fun actions() = log.filter { Regex("PHONE (answer|reject|end|place).*").matches(it) }

    private fun modes(test: () -> Unit) {
        for (full in listOf(false, true)) {
            phone.full = full
            told.clear()
            log.clear()
            ids = 0
            test()
            assertEquals("everything ended, full=$full", emptyList<String>(), live())
            pass(700_000)
        }
    }

    private fun assertSequences() {
        for ((_, calls) in told.groupBy { it.callId }) assertEquals((1L..calls.size).toList(), calls.map { it.sequence })
    }

    // ------------------------------------------------------------ the vertical path, both sources

    @Test
    fun `an incoming call is announced with number and SIM, answered and ended`() = modes {
        phone.ring(2)
        assertEquals(listOf("call-1"), live())
        with(told.single()) {
            assertEquals(State.RINGING, state)
            assertEquals(A, address)
            assertEquals(2, subscriptionId)
            assertEquals(1L, sequence)
            assertTrue(incoming)
            assertEquals("", clientCallId)
            assertEquals(0L, connectedAtMs)
        }
        assertNull(answer("call-1"))
        assertEquals("Ack is not the news", State.RINGING, last("call-1").state)
        pass(100)
        assertEquals(State.ACTIVE, last("call-1").state)
        assertTrue(last("call-1").connectedAtMs > 0)
        assertNull("safe to repeat", answer("call-1"))
        assertNull(end("call-1"))
        pass(100)
        assertEquals(listOf(State.RINGING, State.ACTIVE, State.ENDED), states("call-1"))
        assertEquals(EndReason.LOCAL, last("call-1").endReason)
        assertEquals(Code.NOT_FOUND, end("call-1"))
        assertEquals(Code.NOT_FOUND, answer("call-1"))
        assertEquals(listOf("PHONE answer", "PHONE end"), actions().map { it.substringBeforeLast(' ') })
        assertSequences()
    }

    @Test
    fun `a rejected call, a missed call and one ended far away`() = modes {
        phone.ring()
        assertNull(reject("call-1"))
        pass(100)
        assertEquals(EndReason.REJECTED, last("call-1").endReason)
        phone.ring()
        phone.finish(0, EndReason.MISSED)
        assertEquals(EndReason.MISSED, last("call-2").endReason)
        phone.ring()
        phone.connect(0)
        assertEquals(Code.INVALID_ARGUMENT, reject("call-3")) // answered on the phone: keep it
        phone.finish(0, EndReason.REMOTE)
        // Without the service Android does not say who it was.
        assertEquals(if (phone.full) EndReason.REMOTE else EndReason.END_REASON_UNSPECIFIED, last("call-3").endReason)
        assertEquals(1, actions().size)
        assertSequences()
    }

    @Test
    fun `ending a ringing call rejects it`() = modes {
        phone.ring()
        assertNull(end("call-1"))
        pass(100)
        assertEquals(EndReason.REJECTED, last("call-1").endReason)
    }

    @Test
    fun `a placed call carries the id of the iPhone from its first state`() = modes {
        assertNull(place(sim = 2))
        assertTrue("Ack first", told.isEmpty())
        assertTrue(actions().single().startsWith("PHONE place sim=2"))
        pass(100)
        with(told.first()) {
            assertEquals(State.DIALING, state)
            assertEquals("uuid-1", clientCallId)
            assertEquals(B, address)
            assertEquals(2, subscriptionId)
            assertFalse(incoming)
        }
        pass(600)
        assertEquals(if (phone.full) listOf(State.DIALING, State.ACTIVE) else listOf(State.DIALING), states("call-1"))
        assertTrue(told.all { it.clientCallId == "uuid-1" })
        assertNull(end("call-1"))
        pass(100)
        assertEquals(EndReason.LOCAL, last("call-1").endReason)
        assertSequences()
    }

    @Test
    fun `a repeated PlaceCall does not dial again for ten minutes`() = modes {
        assertNull(place())
        assertNull(place())
        pass(100)
        assertNull(end("call-1"))
        pass(599_000)
        assertNull("also after the call", place())
        assertEquals(1, actions().count { "place" in it })
        assertNull("another iPhone's id is another id", place(id = "uuid-1", on = FakeSession()))
        pass(100)
        assertNull(end("call-2"))
        pass(700_000)
        assertNull(place())
        assertEquals(3, actions().count { "place" in it })
        pass(100)
        assertNull(end("call-3"))
        pass(100)
    }

    @Test
    fun `a call that nobody sees in time is not given to the next one`() = modes {
        assertNull(place("+155501${FakePhone.NOTHING}"))
        assertEquals("one at a time", Code.BUSY, place(id = "uuid-2"))
        pass(10_000)
        phone.dial(1, "+155501${FakePhone.NOTHING}")
        assertEquals(listOf("call-1" to ""), told.map { it.callId to it.clientCallId }.distinct())
        phone.finish(0, EndReason.REMOTE)
        assertNull(place(id = "uuid-2"))
        pass(100)
        assertEquals("uuid-2", last("call-2").clientCallId)
        phone.finish(0, EndReason.REMOTE)
    }

    @Test
    fun `refused numbers never reach the phone`() {
        for (n in listOf("112", "911", "999", "000", "110", "115", "1-1-2", "(911)", " 112 ")) assertEquals(n, Code.INVALID_ARGUMENT, place(n))
        for (n in listOf("", "+", "abc", "*21*5550100#", "#31#5550100", "555,1", "555;1", "tel:5550100", "۱۲۳", "5+5", "9".repeat(21), "5".padEnd(60))) {
            assertEquals(n, Code.INVALID_ARGUMENT, place(n))
        }
        for (id in listOf("", "a b", "x".repeat(65), "a\n")) assertEquals(Code.INVALID_ARGUMENT, place(id = id))
        assertEquals(Code.INVALID_ARGUMENT, place(sim = -1))
        assertEquals(Code.NOT_FOUND, place(sim = 7))
        assertTrue(log.isEmpty())
        assertNull("a refused one is not remembered", place("+1 (555) 019-9000"))
    }

    @Test
    fun `emergency is decided safely when Android does not answer`() {
        assertTrue(PhoneNumbers.isEmergency("112") { false })
        assertTrue(PhoneNumbers.isEmergency("5550100") { true })
        assertFalse(PhoneNumbers.isEmergency("118") { false })
        assertTrue(PhoneNumbers.isEmergency("125") { throw IllegalStateException() })
        assertTrue(PhoneNumbers.isEmergency("1234") { null })
        assertFalse(PhoneNumbers.isEmergency("12345") { throw SecurityException() })
    }

    @Test
    fun `an emergency call is shown but not ended from far away`() = modes {
        phone.dial(1, "112")
        if (phone.full) assertEquals(Code.INVALID_ARGUMENT, end("call-1"))
        assertTrue(actions().isEmpty())
        phone.finish(0, EndReason.LOCAL)
    }

    @Test
    fun `missing permissions are told, and nothing is remembered`() {
        phone.full = false
        phone.ring()
        phone.allowed = false
        for (code in listOf(answer("call-1"), reject("call-1"), end("call-1"))) assertEquals(Code.PERMISSION_DENIED, code)
        phone.finish(0, EndReason.MISSED)
        assertEquals("not our doing", EndReason.MISSED, last("call-1").endReason)
        assertEquals(Code.PERMISSION_DENIED, place())
        phone.allowed = true
        assertNull(place())
        assertEquals(1, actions().size)
    }

    @Test
    fun `a PlaceCall that was not allowed may be repeated with the same id`() {
        phone.mayPlace = false
        assertEquals(Code.PERMISSION_DENIED, place())
        phone.mayPlace = true
        assertNull(place())
        assertEquals(1, actions().size)
    }

    @Test
    fun `a call dialled on the other SIM in the same moment is not the placed one`() = modes {
        assertNull(place("5550188${FakePhone.NOTHING}", sim = 2))
        phone.dial(1)
        assertEquals("", last("call-1").clientCallId)
        phone.finish(0, EndReason.LOCAL)
    }

    // ------------------------------------------------------------ two calls

    @Test
    fun `with the service a second call can be rejected but not answered, and the first goes on`() {
        phone.ring(1)
        answer("call-1")
        pass(100)
        phone.ring(1, B)
        assertEquals(listOf("call-1", "call-2"), live())
        assertEquals(State.RINGING, last("call-2").state)
        assertEquals(Code.BUSY, answer("call-2"))
        assertEquals(Code.BUSY, place(id = "other"))
        assertNull(reject("call-2"))
        pass(100)
        assertEquals(EndReason.REJECTED, last("call-2").endReason)
        assertEquals(State.ACTIVE, last("call-1").state)
        assertEquals(listOf("PHONE answer 1", "PHONE reject 2"), actions())
        assertNull(end("call-1"))
        pass(100)
        assertEquals(emptyList<String>(), live())
        assertSequences()
    }

    @Test
    fun `with the service a second call answered on the phone holds the first`() {
        phone.ring(1)
        phone.connect(0)
        phone.ring(2, B)
        phone.connect(0)
        assertEquals(State.HOLDING, last("call-1").state)
        assertEquals(State.ACTIVE, last("call-2").state)
        val connected = last("call-1").connectedAtMs
        assertNull("exactly the held one", end("call-1"))
        pass(100)
        assertEquals(listOf("call-2"), live())
        assertEquals(connected, last("call-1").connectedAtMs)
        phone.hold(0, true)
        assertEquals(State.HOLDING, last("call-2").state)
        phone.hold(0, false)
        phone.finish(0, EndReason.REMOTE)
        assertEquals(listOf(State.RINGING, State.ACTIVE, State.HOLDING, State.ACTIVE, State.ENDED), states("call-2"))
    }

    /** call-1 on hold, call-2 talks. */
    private fun two() {
        phone.ring(1)
        answer("call-1")
        pass(100)
        phone.ring(1, B)
        assertNull(answerHolding("call-2"))
        pass(100)
    }

    @Test
    fun `a call is put on hold and taken back`() {
        phone.ring(1)
        assertEquals("alone there is nothing to hold", listOf(Hold.HOLD_NOT_NOW), holds())
        assertEquals(Code.INVALID_ARGUMENT, hold("call-1", true))
        answer("call-1")
        pass(100)
        assertEquals(listOf(Hold.HOLD_READY), holds())
        assertNull("it talks already", hold("call-1", false))
        assertNull(hold("call-1", true))
        assertNull("a repeat reaches Android once", hold("call-1", true))
        pass(100)
        assertEquals(State.HOLDING, last("call-1").state)
        assertEquals(Hold.HOLD_READY, last("call-1").hold)
        assertNull(hold("call-1", true))
        assertNull(hold("call-1", false))
        pass(100)
        assertEquals(State.ACTIVE, last("call-1").state)
        assertEquals(listOf("PHONE hold 1", "PHONE unhold 1"), log.filter { "hold" in it })
        assertNull("at once again, which is no repeat", hold("call-1", true))
        pass(100)
        assertEquals(State.HOLDING, last("call-1").state)
        assertEquals(Code.NOT_FOUND, hold("nobody", true))
        assertSequences()
    }

    @Test
    fun `a second call is answered while the first is put on hold, and they are swapped`() {
        phone.ring(1)
        answer("call-1")
        pass(100)
        phone.ring(1, B)
        assertEquals(listOf(Hold.HOLD_READY, Hold.HOLD_READY), holds())
        assertEquals("nobody said that it may be held", Code.BUSY, answer("call-2"))
        assertNull(answerHolding("call-2"))
        pass(100)
        assertEquals(listOf(State.HOLDING, State.ACTIVE), center.snapshot().callsList.map { it.state })
        assertEquals(listOf(Hold.HOLD_READY, Hold.HOLD_READY), holds())
        assertEquals("that would swap them on some networks", Code.BUSY, hold("call-2", true))
        assertNull(hold("call-1", false))
        pass(100)
        assertEquals(listOf(State.ACTIVE, State.HOLDING), center.snapshot().callsList.map { it.state })
        assertEquals("tones only to the one that talks", Code.INVALID_ARGUMENT, dtmf("call-2", "1"))
        assertNull(dtmf("call-1", "1"))
        assertNull("exactly the one on hold", end("call-2"))
        pass(100)
        assertEquals(listOf("call-1"), live())
        assertEquals(State.ACTIVE, last("call-1").state)
        assertSequences()
    }

    @Test
    fun `only Android takes a held call back by itself`() {
        two()
        phone.finish(0, EndReason.REMOTE)
        pass(5_000)
        assertEquals(State.HOLDING, last("call-1").state)
        hold("call-1", false)
        pass(100)
        phone.ring(1, B)
        answerHolding("call-3")
        pass(100)
        assertNull(end("call-3"))
        pass(200)
        assertEquals("ended on the phone's side", State.ACTIVE, last("call-1").state)
        assertFalse(log.contains("PHONE unhold 3"))
    }

    @Test
    fun `a third call has no room`() {
        two()
        phone.ring(1, "+15550111")
        assertEquals(Hold.HOLD_NOT_NOW, last("call-3").hold)
        assertEquals(Code.BUSY, answerHolding("call-3"))
        assertNull(reject("call-3"))
    }

    @Test
    fun `a network without holding, and what that changes for a call that waits`() {
        phone.holds = false
        phone.ring(1)
        answer("call-1")
        pass(100)
        assertEquals(listOf(Hold.HOLD_NOT_NOW), holds())
        assertEquals(Code.BUSY, hold("call-1", true))
        phone.ring(1, B)
        assertEquals(listOf(Hold.HOLD_NOT_NOW, Hold.HOLD_NOT_NOW), holds())
        assertEquals(Code.BUSY, answerHolding("call-2"))
        assertNull(end("call-1"))
        pass(100)
        assertNull("end and accept", answerHolding("call-2"))
        pass(100)
        assertEquals(State.ACTIVE, last("call-2").state)
    }

    @Test
    fun `without the service holding is said to be not available`() {
        phone.full = false
        phone.ring(1)
        answer("call-1")
        pass(100)
        assertEquals(Hold.HOLD_NOT_AVAILABLE, last("call-1").hold)
        assertEquals(Code.PERMISSION_DENIED, hold("call-1", true))
        phone.ring(1, B)
        assertEquals(Hold.HOLD_NOT_AVAILABLE, last("call-2").hold)
        assertEquals(Code.PERMISSION_DENIED, answerHolding("call-2"))
        assertTrue(actions().none { "hold" in it })
    }

    @Test
    fun `a service that goes away takes holding with it`() {
        phone.ring(1)
        answer("call-1")
        pass(100)
        phone.dropService()
        assertEquals(Hold.HOLD_NOT_AVAILABLE, last("call-1").hold)
        assertSequences()
    }

    @Test
    fun `nobody who talks on this phone is put on hold`() {
        two()
        center.continueHere("call-2")
        assertEquals(listOf(Hold.HOLD_NOT_NOW, Hold.HOLD_NOT_NOW), holds())
        assertEquals(Code.BUSY, hold("call-1", false))
        assertEquals(Code.INVALID_ARGUMENT, hold("call-2", true))
        phone.finish(2, EndReason.REMOTE)
        assertEquals(listOf(Hold.HOLD_READY), holds())
    }

    @Test
    fun `nothing is held around an emergency call`() {
        phone.ring(1)
        answer("call-1")
        pass(100)
        phone.dial(1, "112")
        assertEquals(listOf(Hold.HOLD_NOT_NOW, Hold.HOLD_NOT_NOW), holds())
        assertEquals(Code.INVALID_ARGUMENT, hold("call-1", true))
        assertEquals(Code.INVALID_ARGUMENT, hold("call-1", false))
        phone.ring(1, B)
        assertEquals(Code.INVALID_ARGUMENT, answerHolding("call-3"))
        assertTrue(log.none { "hold" in it })
    }

    @Test
    fun `each call has its own mute, and the phone's follows the one that talks`() {
        two()
        fun muted() = log.lastOrNull { "muted" in it }?.substringAfterLast(' ')
        assertNull(mute("call-2", true))
        assertEquals("true", muted())
        hold("call-1", false)
        pass(100)
        assertEquals("the other is not muted", "false", muted())
        assertNull("only remembered", mute("call-2", true))
        assertEquals("false", muted())
        hold("call-2", false)
        pass(100 + CallCenter.SETTLE_MS)
        assertEquals("true", muted())
        phone.finish(2, EndReason.REMOTE)
        assertEquals("false", muted())
    }

    @Test
    fun `what an iPhone takes back is said before Android is asked`() {
        val taken = ArrayList<String>()
        center.onTaking = { _, id, _ -> taken += "$id ${log.count { "hold" in it }}" }
        two()
        hold("call-1", false)
        assertEquals(listOf("call-1 0", "call-2 0", "call-1 0"), taken)
        assertEquals(1, log.count { "unhold" in it })
    }

    @Test
    fun `without the service nothing is ended while there are two calls`() {
        phone.full = false
        phone.ring(1)
        phone.connect(0)
        phone.ring(1, B)
        assertEquals(listOf("call-1", "call-2"), live())
        assertEquals(B, last("call-2").address)
        assertEquals(Code.BUSY, answer("call-2"))
        assertEquals("Android would end the first one", Code.PERMISSION_DENIED, reject("call-2"))
        assertEquals(Code.PERMISSION_DENIED, end("call-2"))
        assertEquals(Code.PERMISSION_DENIED, end("call-1"))
        assertTrue(actions().isEmpty())
        phone.finish(0, EndReason.REMOTE)
        assertEquals(EndReason.END_REASON_UNSPECIFIED, last("call-2").endReason)
        assertEquals(listOf("call-1"), live())
        assertNull(end("call-1"))
    }

    @Test
    fun `without the service two SIMs have their own calls`() {
        phone.full = false
        phone.ring(1)
        phone.connect(0)
        phone.ring(2, B)
        assertEquals(listOf(1, 2), center.snapshot().callsList.map { it.subscriptionId })
        assertEquals(Code.PERMISSION_DENIED, reject("call-2"))
        phone.finish(1, EndReason.REMOTE)
        assertEquals(listOf("call-2"), live())
        assertNull(answer("call-2"))
        pass(100)
        assertEquals(State.ACTIVE, last("call-2").state)
    }

    @Test
    fun `without the service Android is asked again before it acts`() {
        phone.full = false
        phone.ring(1)
        // Answered on the phone; the news is still on its way to us.
        center.onLineState(1, LineState.OFFHOOK, "")
        center.onLineState(1, LineState.IDLE, "")
        center.onLineState(1, LineState.RINGING, A)
        phone.center = CallCenter(phone, { now }, { 0 }, ::later) // hears the real changes from now on
        phone.connect(0)
        assertEquals(Code.INTERNAL, reject("call-2"))
        assertEquals(Code.INTERNAL, answer("call-2"))
        assertTrue(actions().isEmpty())
    }

    @Test
    fun `without the service nothing is ended while the other SIM is busy with something else`() {
        phone.full = false
        phone.ring(1)
        phone.connect(0)
        phone.center = CallCenter(phone, { now }, { 0 }, ::later) // the first one does not hear of the second call
        phone.ring(2, B)
        assertEquals(1, live().size)
        assertEquals(Code.INTERNAL, end("call-1"))
        assertTrue(actions().isEmpty())
    }

    @Test
    fun `without the service a repeated end does not meet another call`() {
        phone.full = false
        phone.ring()
        phone.connect(0)
        assertNull(end("call-1"))
        assertNull(end("call-1"))
        assertEquals(1, actions().size)
        now += CallCenter.REPEAT_MS // it did not work: try again
        assertNull(end("call-1"))
        assertEquals(2, actions().size)
    }

    // ------------------------------------------------------------ details of the lines

    @Test
    fun `a blocked caller never rings the iPhone`() {
        phone.full = false
        center.onLineState(1, LineState.RINGING, A)
        assertTrue(told.isEmpty())
        center.onLineState(1, LineState.IDLE, "")
        center.onPhoneState(LineState.RINGING) // too late
        assertTrue(told.isEmpty())
        // One that passes: Telecom says so a little later.
        center.onPhoneState(LineState.IDLE)
        center.onLineState(1, LineState.RINGING, A)
        center.onPhoneState(LineState.RINGING)
        assertEquals(A, told.single().address)
        center.onLineState(1, LineState.OFFHOOK, "")
        assertEquals(State.ACTIVE, told.last().state)
    }

    @Test
    fun `a number that comes later, and one that never comes`() {
        center.onPhoneState(LineState.RINGING)
        center.onLineState(1, LineState.RINGING, "")
        assertEquals("", told.single().address)
        center.onLineState(1, LineState.RINGING, "")
        assertEquals(1, told.size)
        center.onLineState(1, LineState.RINGING, A)
        assertEquals(listOf("call-1" to 2L), told.drop(1).map { it.callId to it.sequence })
        assertEquals(A, told.last().address)
        center.onLineState(1, LineState.RINGING, "")
        assertEquals(2, told.size)
        center.onLineState(1, LineState.RINGING, B)
        assertEquals(EndReason.MISSED, last("call-1").endReason)
        assertEquals(B, last("call-2").address)
    }

    @Test
    fun `a call that was there before us is active, with nothing claimed`() {
        val fresh = CallCenter(phone, { now }, { 0 }, ::later)
        fresh.onChanged = told::add
        fresh.onLineState(2, LineState.OFFHOOK, "")
        with(told.single()) {
            assertEquals(State.ACTIVE, state)
            assertEquals("", address)
            assertEquals(2, subscriptionId)
            assertEquals(0L, connectedAtMs)
        }
    }

    @Test
    fun `a SIM that is gone takes its call with it`() {
        phone.full = false
        phone.ring(2)
        center.onSubscriptions(setOf(1, 2))
        assertEquals(1, live().size)
        center.onSubscriptions(setOf(1))
        assertEquals(State.ENDED, told.last().state)
        assertTrue(live().isEmpty())
    }

    // ------------------------------------------------------------ details of the service

    @Test
    fun `the service keeps the id the lines gave, whatever comes first`() {
        center.onPhoneState(LineState.RINGING)
        center.onLineState(1, LineState.RINGING, "0155550100")
        val call = service()
        center.onServiceCall(call, CallInfo(State.RINGING, true, "+155550100", 1))
        assertEquals(listOf("call-1"), live())
        assertEquals("+155550100", last("call-1").address)
        center.onServiceCall(call, CallInfo(State.RINGING, true, "+155550100", 1))
        assertEquals("no news, no message", 2, told.size)
        center.onServiceCall(call, CallInfo(null, true, "+155550100", 1))
        assertEquals(2, told.size)
        center.onServiceCall(call, CallInfo(State.ACTIVE, true, "+155550100", 1, 5_000))
        center.onLineState(1, LineState.OFFHOOK, "")
        assertEquals(5_000L, last("call-1").connectedAtMs)
        center.onServiceCall(call, CallInfo(State.ENDED, true, "", 1, endReason = EndReason.REMOTE))
        center.onServiceCall(call, CallInfo(State.ACTIVE, true, "", 1)) // late
        center.onServiceCallRemoved(call)
        center.onServiceGone()
        center.onLineState(1, LineState.OFFHOOK, "") // the line is later than the service
        center.onLineState(1, LineState.IDLE, "")
        assertEquals(listOf(State.RINGING, State.ACTIVE, State.ENDED), states("call-1"))
        assertEquals(setOf("call-1"), told.map { it.callId }.toSet())
        // And the next call is a new one.
        center.onPhoneState(LineState.IDLE)
        center.onPhoneState(LineState.RINGING)
        center.onLineState(1, LineState.RINGING, A)
        assertEquals(listOf("call-2"), live())
    }

    @Test
    fun `calls of two SIMs are not mixed up when the service takes over`() {
        center.onLineState(1, LineState.OFFHOOK, "")
        center.onPhoneState(LineState.RINGING)
        center.onLineState(2, LineState.RINGING, B)
        val (a, b) = service() to service()
        center.onServiceCall(b, CallInfo(State.RINGING, true, B, 2))
        center.onServiceCall(a, CallInfo(State.ACTIVE, false, A, 1, 7_000))
        assertEquals(listOf(1 to A, 2 to B), center.snapshot().callsList.map { it.subscriptionId to it.address })
        assertEquals(2, ids)
        center.onServiceCallRemoved(b)
        assertEquals("call-2", told.last().callId)
    }

    @Test
    fun `without numbers the service's calls find theirs by SIM and by what is possible`() {
        val fresh = CallCenter(phone, { now }, { 0 }, ::later)
        fresh.onLineState(1, LineState.OFFHOOK, "")
        fresh.onLineState(2, LineState.OFFHOOK, "")
        val ids = fresh.snapshot().callsList.associate { it.subscriptionId to it.callId }
        fresh.onServiceCall(service(), CallInfo(State.RINGING, true, "", 1)) // a second call on SIM 1
        fresh.onServiceCall(service(), CallInfo(State.ACTIVE, true, B, 2))
        fresh.onServiceCall(service(), CallInfo(State.HOLDING, true, A, 1))
        val calls = fresh.snapshot().callsList
        assertEquals(3, calls.size)
        assertEquals(ids.getValue(2), calls.single { it.address == B }.callId)
        assertEquals(ids.getValue(1), calls.single { it.address == A }.callId)
    }

    @Test
    fun `a line that is late after the service does not bring the call back`() {
        center.onPhoneState(LineState.RINGING)
        center.onLineState(1, LineState.RINGING, "")
        val call = service()
        center.onServiceCall(call, CallInfo(State.RINGING, true, A, 1))
        center.onServiceCallRemoved(call)
        center.onServiceGone()
        center.onLineState(1, LineState.RINGING, A)
        center.onLineState(1, LineState.IDLE, "")
        assertEquals(listOf("call-1"), told.map { it.callId }.distinct())
    }

    @Test
    fun `a service that goes away in the middle leaves the call to the line`() {
        phone.ring()
        phone.connect(0)
        phone.dropService()
        assertEquals(listOf("call-1"), live())
        assertEquals(State.ACTIVE, last("call-1").state)
        assertNull(end("call-1"))
        pass(100)
        assertEquals(State.ENDED, last("call-1").state)
        assertEquals(listOf("call-1"), told.map { it.callId }.distinct())
    }

    @Test
    fun `a call the iPhone has no state for appears when it has one`() {
        val call = service()
        center.onServiceCall(call, CallInfo(null, true, A, 1))
        assertTrue(told.isEmpty())
        center.onServiceCall(call, CallInfo(State.RINGING, true, A, 1))
        assertEquals(1, told.size)
        val gone = service()
        center.onServiceCall(gone, CallInfo(State.ENDED, true, A, 1))
        center.onServiceCallRemoved(gone)
        assertEquals(1, told.size)
    }

    // ------------------------------------------------------------ mute and tones

    @Test
    fun `tones are played one after the other`() {
        phone.ring()
        assertEquals(Code.INVALID_ARGUMENT, dtmf("call-1", "1"))
        phone.connect(0)
        for (bad in listOf("", "1,2", "x", "1".repeat(33), "١")) assertEquals(bad, Code.INVALID_ARGUMENT, dtmf("call-1", bad))
        log.clear()
        assertNull(dtmf("call-1", "1#"))
        assertNull(dtmf("call-1", "A"))
        pass(CallCenter.TONE_MS - 1)
        assertEquals(listOf("PHONE tone 1 1"), log)
        pass(2_000)
        assertEquals(listOf("1", "end", "#", "end", "A", "end"), log.map { it.substringAfter("tone").let { t -> if (t.startsWith("-end")) "end" else t.last().toString() } })
        assertNull(dtmf("call-1", "1".repeat(32)))
        assertNull(dtmf("call-1", "1".repeat(32)))
        assertEquals(Code.BUSY, dtmf("call-1", "1"))
        phone.finish(0, EndReason.REMOTE)
        log.clear()
        pass(60_000)
        assertFalse("not into the next call", log.any { "tone " in it })
    }

    @Test
    fun `mute and tones need the service`() {
        phone.ring()
        phone.connect(0)
        assertNull(mute("call-1", true))
        assertEquals("PHONE muted 1 true", log.last())
        phone.dropService()
        assertEquals(Code.PERMISSION_DENIED, mute("call-1", false))
        assertEquals(Code.PERMISSION_DENIED, dtmf("call-1", "1"))
        assertEquals(Code.NOT_FOUND, mute("x", true))
    }

    @Test
    fun `a mute from the iPhone does not outlive its call`() {
        phone.ring()
        phone.connect(0)
        assertNull(mute("call-1", true))
        log.clear()
        phone.finish(0, EndReason.REMOTE)
        assertTrue(log.toString(), log.any { it.startsWith("PHONE muted") && it.endsWith("false") })
    }

    @Test
    fun `without a mute from the iPhone nothing is unmuted`() {
        phone.ring()
        phone.connect(0)
        assertNull(mute("call-1", true))
        assertNull(mute("call-1", false))
        log.clear()
        phone.finish(0, EndReason.REMOTE)
        assertFalse(log.toString(), log.any { it.startsWith("PHONE muted") })
    }

    private fun phoneMutes() = log.filter { it.startsWith("PHONE muted") }.map { it.endsWith("true") }

    private fun inCall() {
        phone.ring()
        phone.connect(0)
        log.clear()
    }

    private val silent = PhoneSilence(mic = true, ear = true)

    @Test
    fun `mute also reaches the sound of the iPhone`() {
        inCall()
        assertNull(mute("call-1", true))
        assertNull(mute("call-1", false))
        assertEquals(listOf("call-1" to true, "call-1" to false), uplink)
        phone.dropService()
        assertEquals(Code.PERMISSION_DENIED, mute("call-1", true))
        assertEquals("refused is refused", 2, uplink.size)
    }

    @Test
    fun `while this phone is silenced the iPhone's mute is about the iPhone only`() {
        inCall()
        center.onSilence(silent)
        assertNull(mute("call-1", true))
        assertNull(mute("call-1", false))
        assertEquals(listOf("call-1" to true, "call-1" to false), uplink)
        phone.dropService()
        assertNull("nothing on this phone is needed for it", mute("call-1", true))
        assertTrue(log.toString(), phoneMutes().isEmpty())
        pass(60_000)
        assertTrue(phoneMutes().isEmpty())
    }

    @Test
    fun `a silent phone does not stay on its loudspeaker`() {
        inCall()
        center.onSpeaker()
        assertTrue("its own business", log.none { it.contains("ear") })
        center.onSilence(silent)
        val before = log.count { it.contains("ear") }
        center.onSpeaker()
        assertEquals(log.toString(), before + 1, log.count { it.contains("ear") })
        center.onSilence(PhoneSilence.NONE)
        center.onSpeaker()
        assertEquals(before + 1, log.count { it.contains("ear") })
    }

    @Test
    fun `a mute that still counts closes this phone's microphone when the sound is gone`() {
        inCall()
        center.onSilence(silent)
        assertNull(mute("call-1", true))
        center.onSilence(PhoneSilence.NONE)
        pass(CallCenter.SETTLE_MS - 1)
        assertTrue("the sound may only change its way", phoneMutes().isEmpty())
        pass(1)
        assertEquals(listOf(true), phoneMutes())
        assertNull(mute("call-1", false))
        assertEquals(listOf(true, false), phoneMutes())
    }

    @Test
    fun `sound that changes its way opens and closes nothing`() {
        inCall()
        assertNull(mute("call-1", true))
        center.onSilence(silent)
        assertNull(mute("call-1", false))
        center.onSilence(PhoneSilence.NONE)
        pass(500)
        center.onSilence(silent)
        pass(60_000)
        assertEquals("only the first one", listOf(true), phoneMutes())
        center.onSilence(PhoneSilence.NONE)
        pass(2_000)
        assertEquals("what we set before is undone in the end", listOf(true, false), phoneMutes())
    }

    @Test
    fun `what we muted before is undone with the call`() {
        inCall()
        assertNull(mute("call-1", true))
        center.onSilence(silent)
        assertNull(mute("call-1", false))
        phone.finish(0, EndReason.REMOTE)
        assertEquals(listOf(true, false), phoneMutes())
        center.onSilence(PhoneSilence.NONE)
        pass(60_000)
        assertEquals(2, phoneMutes().size)
    }

    @Test
    fun `whoever took the call back on this phone is not muted from the iPhone`() {
        inCall()
        center.onSilence(silent)
        assertNull(mute("call-1", true))
        center.onSilence(PhoneSilence(takenBack = true))
        pass(60_000)
        assertNull(mute("call-1", false))
        assertNull(mute("call-1", true))
        assertTrue(phoneMutes().isEmpty())
        assertEquals("but the iPhone's voice is", "call-1" to true, uplink.last())
        center.onSilence(PhoneSilence.NONE)
        pass(60_000)
        assertTrue(phoneMutes().isEmpty())
        phone.finish(0, EndReason.REMOTE)
        assertTrue(phoneMutes().isEmpty())
    }

    @Test
    fun `taking it back undoes a mute that the iPhone has ended meanwhile`() {
        inCall()
        assertNull(mute("call-1", true))
        center.onSilence(silent)
        assertNull(mute("call-1", false))
        center.onSilence(PhoneSilence(takenBack = true))
        assertEquals(listOf(true, false), phoneMutes())
    }

    // ------------------------------------------------------------ MoveCall

    private fun move(id: String, target: MoveCall.Target) = ask(handler = center::move) { setMoveCall(MoveCall.newBuilder().setCallId(id).setTarget(target)) }

    private fun ears() = log.count { it.startsWith("PHONE ear") }

    @Test
    fun `a call given to this phone is told to everybody, and is off the loudspeaker`() {
        inCall()
        val before = last("call-1")
        assertNull(move("call-1", MoveCall.Target.PHONE))
        assertTrue(last("call-1").onPhone)
        assertEquals("the call itself is not touched", before.state, last("call-1").state)
        assertEquals(before.sequence + 1, last("call-1").sequence)
        assertTrue(center.snapshot().callsList.single().onPhone)
        assertEquals(1, ears())
        assertTrue(actions().isEmpty())
        val told = told.size
        assertNull("safe to repeat", move("call-1", MoveCall.Target.PHONE))
        assertEquals(told, this.told.size)
        assertEquals(1, ears())
        assertNull(move("call-1", MoveCall.Target.REMOTE))
        assertFalse(last("call-1").onPhone)
        assertEquals("the route is whoever holds it", 1, ears())
        phone.finish(0, EndReason.REMOTE)
        phone.ring()
        assertFalse("a new call is the iPhone's", last("call-2").onPhone)
        assertSequences()
    }

    @Test
    fun `without full call control it is only told`() {
        phone.full = false
        inCall()
        assertNull(move("call-1", MoveCall.Target.PHONE))
        assertTrue(last("call-1").onPhone)
        assertEquals(0, ears())
    }

    @Test
    fun `what cannot be moved`() {
        assertEquals(Code.NOT_FOUND, move("call-1", MoveCall.Target.PHONE))
        phone.ring()
        assertEquals(Code.INVALID_ARGUMENT, move("call-1", MoveCall.Target.PHONE))
        assertFalse(last("call-1").onPhone)
        phone.connect(0)
        assertEquals(Code.INVALID_ARGUMENT, move("call-1", MoveCall.Target.TARGET_UNSPECIFIED))
        phone.finish(0, EndReason.REMOTE)
        assertEquals(Code.NOT_FOUND, move("call-1", MoveCall.Target.REMOTE))
    }

    @Test
    fun `whoever goes on here is heard - the iPhone's mute ends`() {
        inCall()
        assertNull(mute("call-1", true))
        assertNull(move("call-1", MoveCall.Target.PHONE))
        assertEquals(listOf(true, false), phoneMutes())
        assertEquals("call-1" to false, uplink.last())
        pass(60_000)
        assertEquals(2, phoneMutes().size)
    }

    @Test
    fun `a mute from before the silence ends after it`() {
        inCall()
        assertNull(mute("call-1", true))
        center.onSilence(silent)
        assertNull(move("call-1", MoveCall.Target.PHONE))
        assertEquals("our microphone is still held silent", listOf(true), phoneMutes())
        center.onSilence(PhoneSilence.NONE)
        pass(CallCenter.SETTLE_MS)
        assertEquals(listOf(true, false), phoneMutes())
    }

    @Test
    fun `a mute that was only about the iPhone's voice does not close this phone's microphone`() {
        inCall()
        center.onSilence(silent)
        assertNull(mute("call-1", true))
        assertNull(move("call-1", MoveCall.Target.PHONE))
        center.onSilence(PhoneSilence.NONE)
        pass(60_000)
        assertTrue(phoneMutes().toString(), phoneMutes().isEmpty())
    }

    // ------------------------------------------------------------ taking it on the phone, and help

    @Test
    fun `the user takes the call on this phone`() {
        inCall()
        assertNull(mute("call-1", true))
        center.continueHere("call-1")
        assertTrue(last("call-1").onPhone)
        assertEquals(State.ACTIVE, last("call-1").state)
        assertEquals(listOf(true, false), phoneMutes())
        assertEquals(1, ears())
        val told = told.size
        center.continueHere("call-1")
        center.continueHere("no such call")
        assertEquals(told, this.told.size)
        assertNull("and gives it back", move("call-1", MoveCall.Target.REMOTE))
        assertFalse(last("call-1").onPhone)
        phone.finish(0, EndReason.REMOTE)
        phone.ring()
        center.continueHere("call-2")
        assertFalse("a ringing call is answered, not taken", last("call-2").onPhone)
    }

    @Test
    fun `an emergency call is never the iPhone's`() = modes {
        phone.ring(1, "112")
        phone.connect(0)
        assertTrue(told.all { it.onPhone })
        assertEquals(Code.INVALID_ARGUMENT, move("call-1", MoveCall.Target.REMOTE))
        assertNull("which changes nothing", move("call-1", MoveCall.Target.PHONE))
        assertTrue(center.snapshot().callsList.single().onPhone)
        phone.finish(0, EndReason.REMOTE)
        assertSequences()
    }

    @Test
    fun `what the network calls an emergency is one, and takes the others with it`() {
        val help = service()
        val other = service()
        center.onServiceCall(other, CallInfo(State.ACTIVE, true, "+155550100", 1, 5_000))
        assertFalse(last("call-1").onPhone)
        center.onServiceCall(help, CallInfo(State.DIALING, false, "", 1))
        assertFalse(last("call-2").onPhone)
        center.onServiceCall(help, CallInfo(State.DIALING, false, "", 1, emergency = true))
        assertTrue(last("call-2").onPhone)
        assertTrue("nothing of this phone's sound goes anywhere", last("call-1").onPhone)
        assertEquals(Code.INVALID_ARGUMENT, move("call-1", MoveCall.Target.REMOTE))
        center.onServiceCall(help, CallInfo(State.ENDED, false, "", 1, endReason = EndReason.REMOTE))
        assertTrue("only when the user wants it", last("call-1").onPhone)
        assertNull(move("call-1", MoveCall.Target.REMOTE))
        assertFalse(last("call-1").onPhone)
        center.onServiceCall(other, CallInfo(State.ENDED, true, "", 1, endReason = EndReason.REMOTE))
        assertSequences()
    }

    @Test
    fun `an emergency number that becomes known later counts from then on`() {
        val call = service()
        center.onServiceCall(call, CallInfo(State.DIALING, false, "", 1))
        assertFalse(last("call-1").onPhone)
        center.onServiceCall(call, CallInfo(State.DIALING, false, "911", 1))
        assertTrue(last("call-1").onPhone)
    }

    /** Before Android is asked, so that this phone is silent by then. */
    @Test
    fun `what an iPhone takes is said before it is dialled, answered or moved`() = modes {
        val wishes = ArrayList<String>()
        center.onTaking = { peer, id, client ->
            assertTrue(peer.isNotEmpty())
            wishes += "$id/$client"
            log += "WISH"
        }
        center.onNotTaken = { wishes += "not" }
        assertNull(place())
        assertTrue(log.indexOf("WISH") < log.indexOfFirst { it.startsWith("PHONE place") })
        assertNull("a repeated one is not dialled again", place())
        assertEquals(listOf("/uuid-1"), wishes)
        pass(5_000)
        phone.finish(0, EndReason.LOCAL)
        phone.ring()
        val id = live().single()
        assertNull(answer(id))
        pass(5_000)
        assertNull("answered already", answer(id))
        assertEquals(listOf("/uuid-1", "$id/"), wishes)
        assertNull(move(id, MoveCall.Target.PHONE))
        assertEquals(2, wishes.size)
        assertNull(move(id, MoveCall.Target.REMOTE))
        assertEquals("$id/", wishes.last())
        phone.finish(0, EndReason.REMOTE)
        wishes.clear()
        // Answered on this phone, refused, an emergency: no wish.
        phone.ring()
        phone.connect(0)
        assertNull(answer(live().single()))
        phone.finish(0, EndReason.REMOTE)
        assertEquals(Code.INVALID_ARGUMENT, place("112", id = "uuid-2"))
        phone.ring(1, "112")
        answer(live().single())
        phone.finish(0, EndReason.REMOTE)
        assertEquals(emptyList<String>(), wishes)
        phone.mayPlace = false
        assertEquals(Code.PERMISSION_DENIED, place(id = "uuid-3"))
        phone.mayPlace = true
        assertEquals("taken back", listOf("/uuid-3", "not"), wishes)
        center.onTaking = { _, _, _ -> }
        center.onNotTaken = {}
    }

    private fun service() = object : ServiceCall {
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
}
