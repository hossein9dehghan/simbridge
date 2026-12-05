package dev.simbridge.remote.call

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.CallSnapshot
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.EndReason
import dev.simbridge.protocol.v1.CallState.State
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.MoveCall
import dev.simbridge.remote.FakeCallSound
import dev.simbridge.remote.FakeCallSystem
import dev.simbridge.remote.FakeLoop
import dev.simbridge.remote.FakeSoundDevice
import dev.simbridge.remote.audio.CallAudio
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.link.LinkFailure
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.simbridge.protocol.v1.Error as ProtoError

/** Telecom and the SIM phone as fakes, in fake time. After every test nothing may be left on the screen that is over. */
class RemoteCallsTest {
    private val loop = FakeLoop()
    private val system = FakeCallSystem()
    private val device = FakeSoundDevice()
    private val asked = ArrayList<Envelope>()

    /** What the phone answers; an Ack. Null: nothing, until the request's time is over. */
    private var answer: (Envelope) -> Result<Envelope>? = { ack() }
    private val sounds = ArrayList<FakeCallSound>()
    private var refusesSound = false
    private var callActive = false
    private val audio = CallAudio(loop, { _, done ->
        loop.later(50) { done(if (refusesSound) null else FakeCallSound().also { sounds += it }) }.let { timer -> { timer.cancel() } }
    }, device, { callActive = it })
    private val calls = RemoteCalls(loop, { e, timeout, done ->
        val built = e.build()
        asked += built
        val result = answer(built)
        if (result != null) loop.later(20) { done(result) } else loop.later(timeout) { done(Result.failure(LinkFailure(LinkFailure.Kind.TIMED_OUT))) }
    }, system, audio)
    private val problems = ArrayList<CallProblem>()

    init {
        calls.onProblem = { problems += it }
        calls.linkChanged(TransportKind.TCP)
    }

    private fun ack(): Result<Envelope> = Result.success(Envelope.newBuilder().setAck(Ack.getDefaultInstance()).build())
    private fun error(code: ProtoError.Code): Result<Envelope> = Result.failure(LinkFailure(LinkFailure.Kind.REMOTE, code))
    private fun lost(): Result<Envelope> = Result.failure(LinkFailure(LinkFailure.Kind.CONNECTION_LOST))

    private fun state(id: String, state: State, sequence: Long, change: CallState.Builder.() -> Unit = {}): CallState =
        CallState.newBuilder().setCallId(id).setState(state).setSequence(sequence).setIncoming(true).setAddress("+15550100").setSubscriptionId(1).apply(change).build()

    private fun say(id: String, state: State, sequence: Long, session: Long = 1, change: CallState.Builder.() -> Unit = {}) {
        calls.receive(Envelope.newBuilder().setCallState(state(id, state, sequence, change)).build(), session)
        loop.run()
    }

    private fun snapshot(session: Long, vararg states: CallState) {
        calls.receive(Envelope.newBuilder().setCallSnapshot(CallSnapshot.newBuilder().addAllCalls(states.toList())).build(), session)
        loop.run()
    }

    private fun after(ms: Long) = loop.advance(ms)
    private fun of(kind: Envelope.PayloadCase) = asked.filter { it.payloadCase == kind }
    private val only get() = calls.calls.single()
    private fun shown() = system.shown.values.toList()

    /** A call that was answered here, with its sound. */
    private fun active(id: String = "a", hold: CallState.Hold = CallState.Hold.HOLD_READY): String {
        say(id, State.RINGING, 1)
        val mine = system.last
        calls.answer(mine)
        after(30)
        say(id, State.ACTIVE, 2) { this.hold = hold }
        after(200)
        return mine
    }

    @After
    fun noGhosts() {
        for (call in calls.calls) call.callId?.let { calls.receive(Envelope.newBuilder().setCallState(state(it, State.ENDED, 1_000)).build(), 99) }
        after(200_000)
        assertEquals(emptyList<LiveCall>(), calls.calls)
        assertEquals(emptyMap<String, ShownState>(), system.shown)
        assertNull("the hardware is off", device.runs)
        assertFalse("Wi-Fi may go", callActive)
        for (sound in sounds) assertTrue(sound.isEnded)
    }

    // ------------------------------------------------------------ ringing

    @Test
    fun aCallRingsOnceFromTwoSessions() {
        say("a", State.RINGING, 1, session = 1)
        say("a", State.RINGING, 1, session = 2)
        assertEquals(listOf("ring +15550100 -"), system.log)
        assertFalse("no sound before it is answered", callActive)
    }

    @Test
    fun aWithheldNumberIsAddedLater() {
        say("a", State.RINGING, 1) { address = "" }
        calls.nameOf = { "Ada" }
        say("a", State.RINGING, 2)
        assertEquals(listOf("ring  -", "update +15550100 Ada"), system.log)
    }

    @Test
    fun namesComeAfterTheCall() {
        say("a", State.RINGING, 1)
        calls.nameOf = { "Ada" }
        calls.namesChanged()
        assertEquals("update +15550100 Ada", system.log.last())
    }

    @Test
    fun answering() {
        say("a", State.RINGING, 1)
        val id = system.last
        system.events.onAnswer(id) // a headset's key
        after(0)
        assertTrue(only.isAnswering)
        assertTrue("Wi-Fi is prepared", callActive)
        assertNull("nothing is heard yet", device.runs)
        after(50)
        assertFalse(of(Envelope.PayloadCase.ANSWER_CALL).single().answerCall.holdOthers)
        say("a", State.ACTIVE, 2)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        after(100)
        assertEquals(CallAudioState.Active(isHeard = true), audio.state)
        assertEquals(true, device.runs)
        assertFalse(device.isMuted)
        say("a", State.ENDED, 3) { endReason = EndReason.REMOTE }
        assertEquals(listOf(CallEnd.REMOTE), system.ends)
        assertTrue(sounds.single().stopped)
    }

    @Test
    fun rejecting() {
        say("a", State.RINGING, 1)
        calls.end(system.last)
        assertEquals("at once, also without the phone", emptyMap<String, ShownState>(), system.shown)
        after(50)
        assertEquals("a", of(Envelope.PayloadCase.REJECT_CALL).single().rejectCall.callId)
        assertTrue(only.isEnding)
    }

    @Test
    fun rejectingWithAText() {
        say("a", State.RINGING, 1)
        val id = system.last
        val outcomes = ArrayList<RejectOutcome>()
        assertTrue(calls.canRejectWithText(only))
        assertTrue(calls.reject(id, "Later", "client-1") { outcomes += it })
        after(50)
        val reject = of(Envelope.PayloadCase.REJECT_CALL).single().rejectCall
        assertEquals("Later" to "client-1", reject.message to reject.clientMessageId)
        assertEquals(listOf(RejectOutcome.REJECTED), outcomes)
        say("a", State.ENDED, 2) { endReason = EndReason.REJECTED }
        assertEquals(1, outcomes.size)
    }

    @Test
    fun aTextForACallThatIsOverOrCannotBeRejectedIsNotSent() {
        for (code in listOf(ProtoError.Code.NOT_FOUND, ProtoError.Code.PERMISSION_DENIED)) {
            val outcomes = ArrayList<RejectOutcome>()
            answer = { error(code) }
            say("a$code", State.RINGING, 1)
            assertTrue(calls.reject(system.last, "Later", "c") { outcomes += it })
            after(50)
            assertEquals(listOf(RejectOutcome.NOT_REJECTED), outcomes)
            say("a$code", State.ENDED, 9)
        }
    }

    @Test
    fun aTextWhoseAnswerWasLostMayHaveBeenSent() {
        val outcomes = ArrayList<RejectOutcome>()
        answer = { null }
        say("a", State.RINGING, 1)
        calls.reject(system.last, "Later", "c") { outcomes += it }
        say("a", State.ENDED, 2)
        assertTrue(outcomes.isEmpty())
        after(10_000)
        assertEquals(listOf(RejectOutcome.UNKNOWN), outcomes)
    }

    @Test
    fun whoGetsNoText() {
        for (number in listOf("", "112", "12345", "MyBank")) assertFalse(number, RemoteCalls.canText(number))
        assertTrue(RemoteCalls.canText("+98 912 555 0100"))
    }

    @Test
    fun answeredOnTheSimPhone() {
        say("a", State.RINGING, 1)
        say("a", State.ACTIVE, 2)
        assertEquals(listOf(CallEnd.ANSWERED_ELSEWHERE), system.ends)
        assertFalse(only.isHere)
        assertFalse(callActive)
        assertTrue(of(Envelope.PayloadCase.END_CALL).isEmpty())
    }

    @Test
    fun whyItStoppedRinging() {
        for ((reason, end) in listOf(
            EndReason.REJECTED to CallEnd.DECLINED_ELSEWHERE, EndReason.MISSED to CallEnd.UNANSWERED, EndReason.REMOTE to CallEnd.UNANSWERED,
            EndReason.ANSWERED_ELSEWHERE to CallEnd.ANSWERED_ELSEWHERE, EndReason.FAILED to CallEnd.FAILED, EndReason.LOCAL to CallEnd.DECLINED_ELSEWHERE,
        )) {
            say("a$reason", State.RINGING, 1)
            say("a$reason", State.ENDED, 2) { endReason = reason }
            assertEquals(end, system.ends.last())
        }
    }

    @Test
    fun telecomDoesNotShowIt() {
        system.refuses = true
        say("a", State.RINGING, 1)
        assertFalse(only.isHere)
        assertTrue("it rings on the SIM phone", problems.isEmpty())
        assertTrue(asked.isEmpty())
    }

    @Test
    fun blockedNumbersDoNotRing() {
        calls.isBlocked = { it.endsWith("100") }
        say("a", State.RINGING, 1)
        assertTrue(system.log.isEmpty())
        assertTrue(only.isBlocked)
        // The number comes a moment after the call.
        say("b", State.RINGING, 1) { address = "" }
        assertEquals(1, system.shown.size)
        say("b", State.RINGING, 2)
        assertEquals(0, system.shown.size)
        calls.isBlocked = { false }
    }

    @Test
    fun repeatsAndOldStatesChangeNothing() {
        active()
        say("a", State.RINGING, 1)
        say("a", State.RINGING, 2)
        assertEquals(LiveCall.State.ACTIVE, only.state)
        say("b", State.ENDED, 2)
        say("b", State.RINGING, 1)
        assertEquals("the end overtook the ringing", 1, calls.calls.size)
    }

    @Test
    fun snapshots() {
        snapshot(1, state("a", State.RINGING, 3))
        assertEquals(listOf("ring +15550100 -"), system.log)
        snapshot(2)
        assertEquals(0, system.shown.size)
        // A faster session announced it while that snapshot was on its way.
        say("a", State.RINGING, 3, session = 1)
        assertEquals(0, calls.calls.size)
        say("a", State.RINGING, 3, session = 3)
        assertEquals(1, system.shown.size)
    }

    @Test
    fun whatIsNotBelievedForever() {
        say("a", State.RINGING, 1)
        after(120_000)
        assertEquals(listOf(CallEnd.UNANSWERED), system.ends)
        snapshot(2, state("a", State.RINGING, 1))
        assertEquals("it still rings", 1, system.shown.size)
    }

    // ------------------------------------------------------------ answers that fail

    @Test
    fun anAnswerThatThePhoneRefuses() {
        answer = { error(ProtoError.Code.PERMISSION_DENIED) }
        say("a", State.RINGING, 1)
        calls.answer(system.last)
        after(100)
        assertEquals(listOf(CallProblem.NOT_ALLOWED), problems)
        assertFalse(only.isHere)
    }

    @Test
    fun anAnswerWithoutAnActiveCall() {
        say("a", State.RINGING, 1)
        calls.answer(system.last)
        after(11_000)
        assertEquals(listOf(CallProblem.ANSWER_FAILED), problems)
        assertEquals(0, system.shown.size)
    }

    @Test
    fun aCallThatIsGone() {
        answer = { error(ProtoError.Code.NOT_FOUND) }
        say("a", State.RINGING, 1)
        calls.answer(system.last)
        after(100)
        assertTrue(calls.calls.isEmpty())
    }

    @Test
    fun androidInTheMiddleOfAChange() {
        var n = 0
        answer = { if (n++ < 2) error(ProtoError.Code.INTERNAL) else ack() }
        say("a", State.RINGING, 1)
        calls.answer(system.last)
        after(1_500)
        assertEquals(3, of(Envelope.PayloadCase.ANSWER_CALL).size)
        say("a", State.ACTIVE, 2)
        assertEquals(listOf(ShownState.ACTIVE), shown())
    }

    @Test
    fun anAnswerDuringABreakIsRepeated() {
        answer = { lost() }
        say("a", State.RINGING, 1)
        calls.answer(system.last)
        after(30)
        calls.linkChanged(null)
        after(2_000)
        answer = { ack() }
        calls.linkChanged(TransportKind.GATT)
        snapshot(2, state("a", State.RINGING, 1))
        after(30)
        assertEquals(2, of(Envelope.PayloadCase.ANSWER_CALL).size)
    }

    @Test
    fun aRejectThatComesTooLateBecomesAnEnd() {
        answer = { if (it.hasRejectCall()) error(ProtoError.Code.INVALID_ARGUMENT) else ack() }
        say("a", State.RINGING, 1)
        calls.end(system.last)
        after(100)
        assertEquals(1, of(Envelope.PayloadCase.END_CALL).size)
    }

    @Test
    fun aFailedHangUpIsOfferedAgain() {
        val id = active()
        answer = { error(ProtoError.Code.PERMISSION_DENIED) }
        calls.end(id)
        after(100)
        assertEquals(listOf(CallProblem.NOT_ALLOWED), problems)
        assertTrue(only.endFailed)
        answer = { ack() }
        calls.end(id)
        after(100)
        assertTrue(only.isEnding)
    }

    // ------------------------------------------------------------ the connection

    @Test
    fun aShortBreakChangesNothing() {
        active()
        calls.linkChanged(null)
        assertTrue(calls.isLinkLost)
        after(9_000)
        calls.linkChanged(TransportKind.TCP)
        snapshot(2, state("a", State.ACTIVE, 2))
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertFalse(calls.isLinkLost)
    }

    @Test
    fun withoutAConnectionARingingCallGoesAfterTenSecondsAndAnActiveOneAfterAMinute() {
        active()
        say("b", State.RINGING, 1)
        calls.linkChanged(null)
        after(10_500)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        after(50_000)
        assertEquals(emptyList<ShownState>(), shown())
        assertTrue("nothing hung up", of(Envelope.PayloadCase.END_CALL).isEmpty())
        // It went on: listed, and not shown as ours.
        calls.linkChanged(TransportKind.GATT)
        snapshot(2, state("a", State.ACTIVE, 2))
        assertFalse(only.isHere)
        assertTrue(calls.canTake(only))
    }

    @Test
    fun aHangUpDuringABreakIsRepeated() {
        val id = active()
        answer = { lost() }
        calls.linkChanged(null)
        calls.end(id)
        assertEquals(emptyList<ShownState>(), shown())
        after(5_000)
        answer = { ack() }
        calls.linkChanged(TransportKind.TCP)
        snapshot(2, state("a", State.ACTIVE, 2))
        after(50)
        assertEquals(2, of(Envelope.PayloadCase.END_CALL).size)
        assertEquals("not rung again", emptyList<ShownState>(), shown())
    }

    @Test
    fun anotherPhoneOrNone() {
        active()
        calls.reset()
        assertEquals(emptyList<LiveCall>(), calls.calls)
        assertEquals(0, system.shown.size)
    }

    // ------------------------------------------------------------ placing

    private fun dialing(id: String, client: String, sequence: Long = 1, state: State = State.DIALING) = say(id, state, sequence) {
        incoming = false
        address = "+15550101"
        clientCallId = client
    }

    @Test
    fun placing() {
        val id = calls.place("+1 555 0101", 2)!!
        assertEquals(listOf(ShownState.DIALING), shown())
        after(30)
        val sent = of(Envelope.PayloadCase.PLACE_CALL).single().placeCall
        assertEquals(listOf(id, 2, "+1 555 0101"), listOf(sent.clientCallId, sent.subscriptionId, sent.address))
        dialing("a", id)
        after(100)
        assertEquals("the ringback is heard", CallAudioState.Active(true), audio.state)
        dialing("a", id, 2, State.ACTIVE)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertNotNull(only.connectedAtMs)
    }

    @Test
    fun theStateMayComeBeforeTheAck() {
        answer = { null }
        val id = calls.place("+15550101", 0)!!
        dialing("a", id)
        after(40_000)
        assertEquals(LiveCall.State.DIALING, only.state)
        assertTrue(problems.isEmpty())
    }

    @Test
    fun whatThePhoneSays() {
        for ((code, problem) in listOf(
            ProtoError.Code.PERMISSION_DENIED to CallProblem.NOT_ALLOWED, ProtoError.Code.BUSY to CallProblem.BUSY, ProtoError.Code.INVALID_ARGUMENT to CallProblem.REFUSED,
        )) {
            answer = { error(code) }
            calls.place("+15550101", 0)
            after(100)
            assertEquals(problem, problems.last())
            assertEquals(0, system.shown.size)
        }
    }

    @Test
    fun noCallStateAfterTheAck() {
        calls.place("+15550101", 0)
        after(10_100)
        assertEquals(listOf(CallProblem.NOT_CONFIRMED), problems)
        assertEquals(listOf(CallEnd.FAILED), system.ends)
    }

    @Test
    fun aLostAckIsAskedForAgainWithTheSameId() {
        var n = 0
        answer = { if (n++ == 0) lost() else ack() }
        val id = calls.place("+15550101", 0)!!
        after(500)
        assertEquals(listOf(id, id), of(Envelope.PayloadCase.PLACE_CALL).map { it.placeCall.clientCallId })
    }

    @Test
    fun withoutAConnectionItWaitsALittle() {
        calls.linkChanged(null)
        calls.place("+15550101", 0)
        after(3_000)
        assertTrue(asked.isEmpty())
        calls.linkChanged(TransportKind.GATT)
        after(200)
        assertEquals(1, of(Envelope.PayloadCase.PLACE_CALL).size)
        calls.linkChanged(null)
        after(20_000)
        calls.place("+15550102", 0)
        after(11_000)
        assertTrue(CallProblem.NOT_CONNECTED in problems || CallProblem.NOT_CONFIRMED in problems)
    }

    @Test
    fun hungUpBeforeThePhoneToldItsId() {
        answer = { null }
        val id = calls.place("+15550101", 0)!!
        after(10)
        calls.end(id)
        assertEquals(0, system.shown.size)
        answer = { ack() }
        dialing("a", id)
        after(50)
        assertEquals("a", of(Envelope.PayloadCase.END_CALL).single().endCall.callId)
        assertEquals("it does not come back", 0, system.shown.size)
    }

    @Test
    fun hungUpBeforeItWasSent() {
        calls.linkChanged(null)
        val id = calls.place("+15550101", 0)!!
        after(300)
        calls.end(id)
        after(300)
        calls.linkChanged(TransportKind.TCP)
        after(1_000)
        assertTrue(asked.isEmpty())
        assertTrue(calls.calls.isEmpty())
        assertTrue(problems.isEmpty())
    }

    @Test
    fun telecomRefusesTheCall() {
        system.refuses = true
        calls.place("+15550101", 0)
        after(100)
        assertEquals(listOf(CallProblem.SYSTEM), problems)
        assertTrue(asked.isEmpty())
        // Or says nothing at all.
        system.refuses = false
        system.isDead = true
        calls.place("+15550101", 0)
        after(6_000)
        assertEquals(listOf(CallProblem.SYSTEM, CallProblem.SYSTEM), problems)
        assertTrue(asked.isEmpty())
        system.isDead = false
    }

    @Test
    fun emergencyNumbersAndCodesAreNeverDialledFromHere() {
        for ((number, problem) in listOf(
            "112" to CallProblem.EMERGENCY, "911" to CallProblem.EMERGENCY, "۱۱۲" to CallProblem.EMERGENCY, " 1-1-2 " to CallProblem.EMERGENCY, "*100#" to CallProblem.SERVICE_CODE,
            "##002#" to CallProblem.SERVICE_CODE, "0912,1" to CallProblem.INVALID_NUMBER, "MyBank" to CallProblem.INVALID_NUMBER, "" to CallProblem.INVALID_NUMBER,
        )) {
            assertNull(number, calls.place(number, 0))
            assertEquals(number, problem, problems.last())
        }
        assertTrue(asked.isEmpty())
        assertTrue(system.log.isEmpty())
        assertTrue(EmergencyNumbers.contains("110", "IR"))
        assertFalse(EmergencyNumbers.contains("115", "GB"))
        assertTrue(EmergencyNumbers.contains("115", "IR"))
    }

    @Test
    fun oneCallIsPlacedAtATime() {
        active()
        assertNull(calls.place("+15550101", 0))
        assertEquals(listOf(CallProblem.BUSY), problems)
    }

    @Test
    fun anOutgoingCallMayStayDialing() {
        val id = calls.place("+15550101", 0)!!
        after(30)
        dialing("a", id)
        after(300_000)
        assertEquals(listOf(ShownState.DIALING), shown())
    }

    // ------------------------------------------------------------ in a call

    @Test
    fun muting() {
        val id = active()
        answer = { null }
        calls.setMuted(id, true)
        assertTrue("at once", device.isMuted)
        after(9_000)
        assertFalse("the phone did not agree", device.isMuted)
        assertEquals(listOf(CallProblem.CONTROL_FAILED), problems)
        answer = { ack() }
        calls.setMuted(id, true)
        after(50)
        assertTrue(only.isMuted)
        calls.setMuted(id, false)
        assertTrue("heard again only when the phone agreed", device.isMuted)
        after(50)
        assertFalse(device.isMuted)
        // A car's key.
        system.events.onMute(true)
        after(50)
        assertTrue(only.isMuted)
    }

    @Test
    fun tones() {
        val id = active()
        calls.playTones(id, "5")
        system.events.onTones(id, "#")
        after(50)
        assertEquals(listOf("5", "#"), of(Envelope.PayloadCase.SEND_DTMF).map { it.sendDtmf.digits })
    }

    @Test
    fun holdingAndTakingBack() {
        val id = active()
        calls.setHeld(id, true)
        assertTrue("silent at once", device.isMuted)
        assertTrue(only.isSwitching)
        after(100)
        assertTrue(of(Envelope.PayloadCase.HOLD_CALL).single().holdCall.held)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        assertEquals(listOf(ShownState.HOLDING), shown())
        assertNull("no microphone on hold", device.runs)
        assertFalse("the connection stays", sounds.single().isEnded)
        assertTrue(calls.canHold(only))
        calls.setHeld(id, false)
        after(100)
        say("a", State.ACTIVE, 4) { hold = CallState.Hold.HOLD_READY }
        after(100)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertEquals(true, device.runs)
        assertEquals("the same connection", 1, sounds.size)
    }

    @Test
    fun whatCannotBeHeld() {
        val id = active(hold = CallState.Hold.HOLD_NOT_AVAILABLE)
        calls.setHeld(id, true)
        assertEquals(listOf(CallProblem.HOLD_NOT_AVAILABLE), problems)
        say("a", State.ACTIVE, 3) { hold = CallState.Hold.HOLD_NOT_NOW }
        calls.setHeld(id, true)
        assertEquals(listOf(CallProblem.HOLD_NOT_AVAILABLE, CallProblem.HOLD_FAILED), problems)
        assertTrue(of(Envelope.PayloadCase.HOLD_CALL).isEmpty())
    }

    @Test
    fun aHoldThatThePhoneDoesNotDo() {
        val id = active()
        answer = { error(ProtoError.Code.BUSY) }
        calls.setHeld(id, true)
        after(100)
        assertEquals(listOf(CallProblem.BUSY), problems)
        assertFalse(device.isMuted)
        answer = { ack() }
        calls.setHeld(id, true)
        after(10_100)
        assertEquals(CallProblem.HOLD_FAILED, problems.last())
        assertFalse(only.isSwitching)
    }

    // ------------------------------------------------------------ a second call

    private fun second(): String {
        active()
        say("b", State.RINGING, 1) {
            address = "+15550102"
            hold = CallState.Hold.HOLD_READY
        }
        return system.last
    }

    @Test
    fun holdAndAnswer() {
        val b = second()
        val line = calls.waiting!!
        assertEquals(b, line.id)
        assertTrue(calls.canAnswerHolding(line))
        calls.answer(b)
        after(100)
        assertTrue(of(Envelope.PayloadCase.ANSWER_CALL).last().answerCall.holdOthers)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        say("b", State.ACTIVE, 2) { hold = CallState.Hold.HOLD_READY }
        after(200)
        assertEquals(listOf(ShownState.HOLDING, ShownState.ACTIVE), shown())
        assertEquals("b", calls.talking!!.callId)
        assertEquals("the sound is the other call's now", 2, sounds.size)
        assertTrue(sounds[0].stopped)
        assertTrue(calls.canSwap)
        // The end of one, and the other comes back by the user's touch only.
        say("b", State.ENDED, 3)
        after(5_000)
        assertEquals(listOf(ShownState.HOLDING), shown())
    }

    @Test
    fun swapping() {
        val b = second()
        calls.answer(b)
        after(100)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        say("b", State.ACTIVE, 2) { hold = CallState.Hold.HOLD_READY }
        after(200)
        calls.swap()
        after(100)
        val sent = of(Envelope.PayloadCase.HOLD_CALL).single().holdCall
        assertEquals("only the one that comes back", "a" to false, sent.callId to sent.held)
        // In the other order, as Android may tell them.
        say("a", State.ACTIVE, 4) { hold = CallState.Hold.HOLD_READY }
        say("b", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        after(200)
        assertEquals(listOf(ShownState.ACTIVE, ShownState.HOLDING), shown())
        assertEquals("a", calls.talking!!.callId)
        assertEquals(CallAudioState.Active(true), audio.state)
        assertFalse(device.isMuted)
        assertTrue(problems.isEmpty())
    }

    @Test
    fun telecomHoldsTheOneWhenTheOtherIsAnswered() {
        val b = second()
        calls.answer(b)
        after(100)
        // Telecom makes room by itself.
        val a = calls.calls.first { it.callId == "a" }.id
        system.events.onHold(a, true)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        say("b", State.ACTIVE, 2) { hold = CallState.Hold.HOLD_READY }
        after(500)
        assertTrue("nothing more is asked of the phone", of(Envelope.PayloadCase.HOLD_CALL).isEmpty())
        assertEquals(listOf(ShownState.HOLDING, ShownState.ACTIVE), shown())
        assertTrue(calls.calls.none { it.isHeldHere })
    }

    @Test
    fun endAndAnswer() {
        val b = second()
        calls.answer(b, holding = false)
        after(100)
        assertEquals("a", of(Envelope.PayloadCase.END_CALL).single().endCall.callId)
        assertEquals("only when the other is over", 1, of(Envelope.PayloadCase.ANSWER_CALL).size)
        say("a", State.ENDED, 3)
        after(100)
        assertEquals("b", of(Envelope.PayloadCase.ANSWER_CALL).last().answerCall.callId)
        say("b", State.ACTIVE, 2)
        after(100)
        assertEquals(listOf(ShownState.ACTIVE), shown())
    }

    @Test
    fun declineTheSecond() {
        val b = second()
        calls.end(b)
        after(100)
        assertEquals("b", of(Envelope.PayloadCase.REJECT_CALL).single().rejectCall.callId)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertEquals(CallAudioState.Active(true), audio.state)
    }

    @Test
    fun aSecondCallThatCannotHoldTheFirst() {
        active(hold = CallState.Hold.HOLD_NOT_AVAILABLE)
        say("b", State.RINGING, 1) { hold = CallState.Hold.HOLD_NOT_AVAILABLE }
        val b = system.last
        assertFalse(calls.canAnswerHolding(calls.waiting!!))
        calls.answer(b)
        assertEquals(listOf(CallProblem.HOLD_FAILED), problems)
        // From a headset.
        system.events.onAnswer(b)
        after(100)
        assertEquals(CallProblem.BUSY, problems.last())
        assertFalse(calls.calls.first { it.callId == "b" }.isHere)
    }

    // ------------------------------------------------------------ this phone's own calls

    @Test
    fun heldForAnotherCallAndTakenBack() {
        val id = active()
        system.events.onHold(id, true)
        assertTrue("at once", device.isMuted)
        system.events.onOtherCall(true)
        after(100)
        assertTrue(of(Envelope.PayloadCase.HOLD_CALL).single().holdCall.held)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        assertEquals(listOf(ShownState.HOLDING), shown())
        system.events.onOtherCall(false)
        after(1_100)
        assertFalse(of(Envelope.PayloadCase.HOLD_CALL).last().holdCall.held)
        say("a", State.ACTIVE, 4) { hold = CallState.Hold.HOLD_READY }
        after(100)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertEquals(CallAudioState.Active(true), audio.state)
    }

    @Test
    fun heldForAnotherCallWhereTheSimPhoneCannotHold() {
        val id = active(hold = CallState.Hold.HOLD_NOT_AVAILABLE)
        system.events.onOtherCall(true)
        system.events.onHold(id, true)
        after(5_000)
        assertTrue(of(Envelope.PayloadCase.HOLD_CALL).isEmpty())
        assertEquals(listOf(ShownState.HOLDING), shown())
        assertNull("no sound of ours meanwhile", device.runs)
        assertFalse("but the connection stays, so that the SIM phone stays silent", sounds.single().isEnded)
        system.events.onOtherCall(false)
        after(1_100)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertEquals(true, device.runs)
        assertTrue(problems.isEmpty())
    }

    @Test
    fun whatTheUserPutOnHoldStaysThere() {
        val id = active()
        calls.setHeld(id, true)
        after(100)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        system.events.onOtherCall(true)
        system.events.onOtherCall(false)
        after(5_000)
        assertEquals(1, of(Envelope.PayloadCase.HOLD_CALL).size)
        assertEquals(listOf(ShownState.HOLDING), shown())
    }

    @Test
    fun aKeyOfAHeadsetHoldsAndTakesBack() {
        val id = active()
        system.events.onHold(id, true)
        after(100)
        say("a", State.HOLDING, 3) { hold = CallState.Hold.HOLD_READY }
        assertFalse(only.isHeldHere)
        system.events.onHold(id, false)
        after(100)
        assertFalse(of(Envelope.PayloadCase.HOLD_CALL).last().holdCall.held)
        say("a", State.ACTIVE, 4)
        after(100)
        assertEquals(listOf(ShownState.ACTIVE), shown())
    }

    // ------------------------------------------------------------ going on with a call on the other phone

    @Test
    fun givingItToTheSimPhone() {
        val id = active()
        calls.giveToPhone(id)
        assertTrue(only.isMoving)
        after(100)
        assertEquals(MoveCall.Target.PHONE, of(Envelope.PayloadCase.MOVE_CALL).single().moveCall.target)
        assertEquals(listOf(CallEnd.ANSWERED_ELSEWHERE), system.ends)
        assertTrue(only.isOnPhone)
        assertTrue(sounds.single().stopped)
        assertTrue("without EndCall", of(Envelope.PayloadCase.END_CALL).isEmpty())
        // A snapshot does not bring it back.
        snapshot(5, state("a", State.ACTIVE, 3) { onPhone = true })
        assertEquals(0, system.shown.size)
    }

    @Test
    fun withoutAnAckEverythingStays() {
        val id = active()
        answer = { null }
        calls.giveToPhone(id)
        after(5_100)
        assertEquals(listOf(CallProblem.MOVE_FAILED), problems)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        assertEquals(CallAudioState.Active(true), audio.state)
    }

    @Test
    fun anOlderSimPhoneIsLeftToItself() {
        val id = active()
        calls.setMuted(id, true)
        after(50)
        answer = { if (it.hasMoveCall()) error(ProtoError.Code.UNSUPPORTED) else ack() }
        calls.giveToPhone(id)
        after(100)
        assertFalse(of(Envelope.PayloadCase.SET_MUTED).last().setMuted.muted)
        assertEquals(0, system.shown.size)
    }

    @Test
    fun takenOnTheSimPhone() {
        active()
        say("a", State.ACTIVE, 3) { onPhone = true }
        assertEquals(listOf(CallEnd.ANSWERED_ELSEWHERE), system.ends)
        assertTrue(of(Envelope.PayloadCase.END_CALL).isEmpty())
        assertTrue(sounds.single().stopped)
    }

    @Test
    fun takingItHere() {
        say("a", State.ACTIVE, 1) { onPhone = true }
        val before = only.id
        assertTrue(calls.canTake(only))
        calls.takeHere(before)
        after(100)
        assertEquals(MoveCall.Target.REMOTE, of(Envelope.PayloadCase.MOVE_CALL).single().moveCall.target)
        assertNotEquals(before, only.id)
        assertEquals("no second call to that number", 0, of(Envelope.PayloadCase.PLACE_CALL).size)
        assertEquals(listOf(ShownState.ACTIVE), shown())
        after(100)
        assertEquals(CallAudioState.Active(true), audio.state)
    }

    @Test
    fun takingItWhereTelecomRefuses() {
        say("a", State.ACTIVE, 1) { onPhone = true }
        system.refuses = true
        calls.takeHere(only.id)
        after(200)
        assertEquals("nobody would carry its sound", listOf(MoveCall.Target.REMOTE, MoveCall.Target.PHONE), of(Envelope.PayloadCase.MOVE_CALL).map { it.moveCall.target })
        assertEquals(listOf(CallProblem.SYSTEM), problems)
        assertFalse(only.isHere)
    }

    @Test
    fun anEmergencyCallIsNeverTakenAndDoesNotRing() {
        say("a", State.ACTIVE, 1) {
            address = "112"
            onPhone = true
        }
        assertFalse(calls.canTake(only))
        calls.takeHere(only.id)
        assertTrue(asked.isEmpty())
        say("b", State.RINGING, 1) { onPhone = true }
        assertEquals(0, system.shown.size)
    }

    @Test
    fun theStateForTheScreens() {
        calls.nameOf = { if (it.endsWith("100")) "Ada" else null }
        val b = second()
        val state = CallsState.of(calls, null, TransportKind.TCP, SoundOutputs()) { calls.nameOf(it) }
        assertEquals("a", state.talking!!.call.callId)
        assertEquals("Ada", state.talking!!.name)
        assertEquals(b, state.ringing!!.id)
        assertTrue(state.ringing!!.canAnswerHolding)
        assertNull(state.held)
        assertTrue(state.isHere)
        assertFalse("no number in a log", state.toString().contains("555"))
    }

    // ------------------------------------------------------------ several devices (several.md)

    @Test
    fun anotherDeviceAnsweredFirst() {
        say("a", State.RINGING, 1) { owner = CallState.Owner.OWNER_NONE }
        val id = system.last
        calls.answer(id)
        after(0)
        answer = { error(ProtoError.Code.BUSY) }
        say("a", State.RINGING, 2) { owner = CallState.Owner.OWNER_OTHER }
        after(100)
        assertEquals(emptyList<ShownState>(), shown())
        assertEquals(listOf(CallEnd.ANSWERED_ELSEWHERE), system.ends)
        assertEquals("told plainly, once", listOf(CallProblem.OTHER_DEVICE), problems)
        say("a", State.ACTIVE, 3) { owner = CallState.Owner.OWNER_OTHER }
        assertTrue(only.isElsewhere && !only.isHere)
        assertNull(device.runs)
        assertTrue("no EndCall", of(Envelope.PayloadCase.END_CALL).isEmpty() && of(Envelope.PayloadCase.REJECT_CALL).isEmpty())
    }

    @Test
    fun anotherDeviceTakesTheCall() {
        active()
        assertNotNull(device.runs)
        say("a", State.ACTIVE, 3) { owner = CallState.Owner.OWNER_OTHER }
        after(100)
        assertEquals(emptyList<ShownState>(), shown())
        assertEquals(CallEnd.ANSWERED_ELSEWHERE, system.ends.last())
        assertEquals(listOf(CallProblem.OTHER_DEVICE), problems)
        assertNull("its sound stops", device.runs)
        assertTrue(of(Envelope.PayloadCase.END_CALL).isEmpty())
        assertTrue("it may be taken back", calls.canTake(only))
    }

    @Test
    fun declinedHereWhileAnotherDeviceAnswered() {
        say("a", State.RINGING, 1)
        answer = { error(ProtoError.Code.INVALID_ARGUMENT) }
        calls.end(system.last)
        say("a", State.RINGING, 2) { owner = CallState.Owner.OWNER_OTHER }
        after(100)
        say("a", State.ACTIVE, 3) { owner = CallState.Owner.OWNER_OTHER }
        after(100)
        assertEquals("only RejectCall, which the phone refused", 1, of(Envelope.PayloadCase.REJECT_CALL).size)
        assertTrue("never EndCall of the other device's call", of(Envelope.PayloadCase.END_CALL).isEmpty())
        assertFalse(only.isEnding)
    }
}
