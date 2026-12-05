package dev.simbridge.remote.call

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.AnswerCall
import dev.simbridge.protocol.v1.CallSnapshot
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.EndCall
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.HoldCall
import dev.simbridge.protocol.v1.MoveCall
import dev.simbridge.protocol.v1.PlaceCall
import dev.simbridge.protocol.v1.RejectCall
import dev.simbridge.protocol.v1.SendDtmf
import dev.simbridge.protocol.v1.SetMuted
import dev.simbridge.remote.audio.CallAudio
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.store.Addresses
import java.util.UUID
import dev.simbridge.protocol.v1.Error as ProtoError

/** One call as this phone knows it. The phone with the SIM is the only source of truth. */
data class LiveCall(
    /** This phone's id, and the `client_call_id` of a call placed here. Another one when it comes back here. */
    val id: String,
    /** The SIM phone's; null until it confirmed a call placed here. */
    val callId: String? = null,
    /** Empty when withheld or not allowed. */
    val number: String,
    val subscription: Int = 0,
    val isIncoming: Boolean,
    val state: State,
    /** It is carried or rings on this phone. False: it lives on the SIM phone only. */
    val isHere: Boolean,
    /** On this phone's clock. */
    val connectedAtMs: Long? = null,
    val isMuted: Boolean = false,
    /** Being answered here. */
    val isAnswering: Boolean = false,
    /** The user hung up or rejected; the phone has not confirmed it yet. */
    val isEnding: Boolean = false,
    /** The phone did not end it when asked. */
    val endFailed: Boolean = false,
    /** The user goes on with it on the SIM phone. */
    val isOnPhone: Boolean = false,
    /** Asked to move, and not answered yet. */
    val isMoving: Boolean = false,
    /** The user does not want to hear it here: it rings on the SIM phone only. */
    val isBlocked: Boolean = false,
    val hold: Hold = Hold.UNKNOWN,
    /** On its way to hold, or back. */
    val isSwitching: Boolean = false,
    /** Another app has a call: this phone has no sound for this one, whatever the SIM phone says. */
    val isHeldHere: Boolean = false,
    /** Another paired device has it (several.md): it answered first, placed it or took it. */
    val isElsewhere: Boolean = false,
) {
    enum class State { RINGING, DIALING, ACTIVE, HOLDING }

    /** What holding can do for a call now, as the phone says. UNKNOWN: an older phone. */
    enum class Hold { UNKNOWN, NOT_AVAILABLE, NOT_NOW, READY }

    /** Answered or placed here. */
    val isCarried: Boolean get() = isHere && state != State.RINGING

    // `toString` would print the number.
    override fun toString(): String = "LiveCall($state)"
}

/** What becomes of a text that goes with a rejection. */
enum class RejectOutcome {
    /** The phone rejected the call and takes care of the text. */
    REJECTED,

    /** It was not rejected: nothing is sent. */
    NOT_REJECTED,
    UNKNOWN,
}

/**
 * The calls of the SIM phone, joined with Android's Telecom on this one (`calls.md`). The SIM phone is the only source of truth; this decides what rings and is
 * shown here, and that nothing is that is over. On the loop. Works without the store and the screens. Nothing here logs or stores a number.
 */
class RemoteCalls(
    private val loop: Loop,
    /** [dev.simbridge.remote.RemoteLink.ask] */
    private val ask: (envelope: Envelope.Builder, timeoutMs: Long, done: (Result<Envelope>) -> Unit) -> Unit,
    private val system: CallSystem,
    val audio: CallAudio,
    private val timing: Timing = Timing(),
    private val clockMs: () -> Long = loop::nowMs,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    class Timing(
        /** Without a connection: how long a ringing call stays, and an active one. */
        val ringingGrace: Long = 10_000,
        val activeGrace: Long = 60_000,
        /** From answering here until the phone says that the call is active. */
        val answer: Long = 10_000,
        /** A new call waits this long for the connection and for the Ack. */
        val place: Long = 20_000,
        /** How long a new call waits for a connection that is not there. */
        val connect: Long = 10_000,
        /** From the Ack of PlaceCall until its first CallState. */
        val firstState: Long = 10_000,
        /** A call that rings this long without any news is not believed any more. */
        val ringing: Long = 120_000,
        val request: Long = 8_000,
        /** Without an answer to MoveCall everything stays as it is. */
        val move: Long = 5_000,
        val poll: Long = 100,
        /** Android was in the middle of a change (INTERNAL). */
        val tryAgain: Long = 400,
        /** What belongs together comes one after the other. */
        val together: Long = 40,
        /** From the end of this phone's other call until a call that was held for it is taken back. */
        val resume: Long = 1_000,
        /** Telecom takes or refuses a new call. */
        val system: Long = 5_000,
    )

    private enum class Kind { ANSWER, REJECT, END, HOLD }
    private enum class Wait { ANSWER, FIRST_STATE, RINGING, HOLD, SYSTEM }
    private class RejectText(val message: String, val clientId: String, val done: (RejectOutcome) -> Unit, var isSent: Boolean = false)

    private val live = ArrayList<LiveCall>()
    val calls: List<LiveCall> get() = live.toList()
    var isLinkLost = false
        private set

    /** On the loop: something of the above, or of the sound, is another now. */
    var onChange: () -> Unit = {}

    /** From the SIM phone's contacts, once they are read. */
    var nameOf: (String) -> String? = { null }
    var onProblem: (CallProblem) -> Unit = {}

    /** blocking.md. Never an emergency number. */
    var isBlocked: (String) -> Boolean = { false }

    private var tracker = CallTracker()
    private var isConnected = false

    /** The user wants silence, and the phone has not answered yet: nothing is sent meanwhile. */
    private val muting = HashSet<String>()
    private val requests = HashSet<Pair<Kind, String>>()
    private val timers = HashMap<Pair<Wait, String>, Loop.Timer>()
    private var lostTimers = emptyList<Loop.Timer>()

    /** Being put into Telecom for a call that the phone gave back. */
    private var taking: String? = null

    /** The user wants a call on hold (true), or back, and the phone has not done it yet. Nothing is sent to a call that goes on hold. */
    private val holdWishes = LinkedHashMap<String, Boolean>()

    /** Telecom asked to hold them. */
    private val heldBySystem = HashSet<String>()

    /** Of them, held for another app's call: taken back when it ends. */
    private val heldForOther = HashSet<String>()
    private var hasOtherCall = false
    private val shown = HashMap<String, ShownState>()
    private var isTelling = false
    private val rejectTexts = HashMap<String, RejectText>()

    init {
        system.events = SystemEvents()
        audio.onChange = { onChange() }
    }

    private fun call(id: String): LiveCall? = live.firstOrNull { it.id == id }

    private fun edit(id: String, change: LiveCall.() -> LiveCall) {
        val at = live.indexOfFirst { it.id == id }
        if (at >= 0) live[at] = live[at].change()
    }

    private fun changed() {
        if (isConnected || live.isEmpty()) isLinkLost = false
        tell()
        updateAudio()
        onChange()
    }

    /** The call of this phone that talks, or the one that is about to; of calls on hold the first. */
    val talking: LiveCall?
        get() {
            val here = live.filter { it.isCarried }
            return here.firstOrNull { it.state != LiveCall.State.HOLDING && holdWishes[it.id] != true } ?: here.firstOrNull { holdWishes[it.id] == false }
                ?: here.firstOrNull { it.state != LiveCall.State.HOLDING } ?: here.firstOrNull()
        }

    /**
     * The sound belongs to the call that was answered or placed here. Also while it is dialing: that is where the other side's ringing is heard, and without
     * full call control the phone never learns more. Of two calls it is the one that talks.
     */
    private fun updateAudio() {
        val here = talking?.takeIf { it.callId != null }
        audio.update(
            here?.let {
                CallAudio.Wanted(
                    it.id, it.callId!!, isAnswered = it.connectedAtMs != null, isHeld = it.state == LiveCall.State.HOLDING || holdWishes[it.id] == true || it.isHeldHere,
                    isMuted = it.isMuted || it.id in muting,
                )
            },
            isPreparing = live.any { it.isHere && (it.state != LiveCall.State.RINGING || it.isAnswering) },
        )
    }

    /** The contacts were read, perhaps only after the process was started for this call. */
    fun namesChanged() {
        for (call in live) if (call.isHere && call.number.isNotEmpty()) nameOf(call.number)?.let { system.update(call.id, call.number, it) }
    }

    // ------------------------------------------------------------ from the phone

    /** A message for this class, with its session. False: something else. */
    fun receive(envelope: Envelope, session: Long): Boolean {
        when {
            envelope.hasCallState() -> if (tracker.apply(envelope.callState, session)) {
                apply(envelope.callState)
                changed()
            }
            envelope.hasCallSnapshot() -> receive(envelope.callSnapshot, session)
            else -> return false
        }
        return true
    }

    private fun receive(snapshot: CallSnapshot, session: Long) {
        val result = tracker.apply(snapshot, session)
        for (callId in result.ended) live.firstOrNull { it.callId == callId }?.let { finish(it.id, CallEnd.REMOTE) }
        result.updated.forEach(::apply)
        // The phone has not done yet what was asked while the connection broke. Requests are safe to repeat.
        for (call in calls) if (call.callId != null) {
            if (call.isEnding) sendEnd(call.id) else if (call.isAnswering && call.state == LiveCall.State.RINGING) sendAnswer(call.id)
        }
        if (holdWishes.isNotEmpty()) settleSoon()
        changed()
    }

    private fun apply(state: CallState) {
        val old = live.firstOrNull { it.callId == state.callId } ?: live.firstOrNull { state.clientCallId.isNotEmpty() && it.id == state.clientCallId && it.callId == null }
        if (state.state == CallState.State.ENDED) {
            old?.let { finish(it.id, reason(state, it)) }
            return
        }
        val new = when (state.state) {
            CallState.State.RINGING -> LiveCall.State.RINGING
            CallState.State.DIALING -> LiveCall.State.DIALING
            CallState.State.HOLDING -> LiveCall.State.HOLDING
            else -> LiveCall.State.ACTIVE
        }
        if (old == null) return add(state, new)
        val id = old.id
        val elsewhere = state.owner == CallState.Owner.OWNER_OTHER
        edit(id) {
            copy(
                callId = state.callId, state = new, isOnPhone = state.onPhone, hold = holdOf(state), subscription = if (state.subscriptionId != 0) state.subscriptionId else subscription,
                isElsewhere = elsewhere,
            )
        }
        // Another device answered first, or took it: it ends here without EndCall, and goes on there (several.md).
        if (elsewhere && old.isHere && !old.isEnding && taking != id) return lost(id, old)
        // The user declined here while another device answered: that is no hang-up of its call.
        if (elsewhere && old.isEnding && old.state == LiveCall.State.RINGING) {
            edit(id) { copy(isEnding = false) }
            settleReject(id, RejectOutcome.NOT_REJECTED)
            return
        }
        // A number the phone learned later. What the user dialled stays.
        if (state.address.isNotEmpty() && old.number.isEmpty()) {
            edit(id) { copy(number = state.address) }
            if (old.isHere) system.update(id, state.address, nameOf(state.address))
            numberLearned(id, new)
        }
        cancel(Wait.FIRST_STATE, id)
        // With a headset's key, for example: from here on only the SIM phone says what it is.
        if (new == LiveCall.State.HOLDING && !hasOtherCall) edit(id) { copy(isHeldHere = false) }
        if (holdWishes[id]?.let { it == (new == LiveCall.State.HOLDING) } == true) dropHold(id)
        if (new != LiveCall.State.RINGING) cancel(Wait.RINGING, id)
        if (new == LiveCall.State.ACTIVE || new == LiveCall.State.HOLDING) {
            edit(id) { if (connectedAtMs == null) copy(connectedAtMs = clockMs()) else this }
            if (old.isIncoming && old.state == LiveCall.State.RINGING) {
                if (old.isAnswering) answered(id) else if (old.isHere) detach(id, CallEnd.ANSWERED_ELSEWHERE)
            }
        }
        // Taken on the SIM phone: the same as giving it away here.
        if (state.onPhone && new != LiveCall.State.RINGING && old.isHere && !old.isEnding) handedOver(id)
        // The user hung up before the phone told its id, or while it was answering.
        if (old.isEnding && (old.callId == null || (old.state == LiveCall.State.RINGING && new != LiveCall.State.RINGING))) sendEnd(id)
    }

    /** It is another device's now. Its sound stops; it stays on the list, where it may be taken back. */
    private fun lost(id: String, old: LiveCall) {
        muting -= id
        cancel(Wait.FIRST_STATE, id)
        edit(id) { copy(isMuted = false, isMoving = false, connectedAtMs = connectedAtMs ?: if (state != LiveCall.State.RINGING) clockMs() else null) }
        detach(id, CallEnd.ANSWERED_ELSEWHERE)
        // The user answered or talks here: say why it went.
        if (old.isAnswering || old.state != LiveCall.State.RINGING) onProblem(CallProblem.OTHER_DEVICE)
    }

    private fun holdOf(state: CallState) = when (state.hold) {
        CallState.Hold.HOLD_NOT_AVAILABLE -> LiveCall.Hold.NOT_AVAILABLE
        CallState.Hold.HOLD_NOT_NOW -> LiveCall.Hold.NOT_NOW
        CallState.Hold.HOLD_READY -> LiveCall.Hold.READY
        else -> LiveCall.Hold.UNKNOWN
    }

    /** The phone may hear of a call a moment before its number: only now it is known whether the user wants to hear it. */
    private fun numberLearned(id: String, state: LiveCall.State) {
        val call = call(id) ?: return
        if (!call.isIncoming || state != LiveCall.State.RINGING || call.isAnswering || call.isEnding) return
        val blocked = isBlocked(call.number)
        if (blocked == call.isBlocked) return
        edit(id) { copy(isBlocked = blocked) }
        if (blocked && call.isHere) {
            leave(id)
            system.end(id, CallEnd.DECLINED_ELSEWHERE)
        } else if (!blocked) {
            edit(id) { copy(isHere = true) }
            ring(id, call.number)
        }
    }

    private fun ring(id: String, number: String) {
        shown[id] = ShownState.RINGING
        system.ring(id, number, if (number.isEmpty()) null else nameOf(number))
        after(timing.ringing, Wait.RINGING, id) { if (call(id)?.state == LiveCall.State.RINGING) drop(id, CallEnd.UNANSWERED) }
    }

    private fun add(state: CallState, new: LiveCall.State) {
        val id = newId()
        val blocked = state.incoming && isBlocked(state.address)
        val rings = new == LiveCall.State.RINGING && state.incoming && !blocked && !state.onPhone && state.owner != CallState.Owner.OWNER_OTHER
        live += LiveCall(
            id, state.callId, state.address, state.subscriptionId, state.incoming, new, rings, if (new == LiveCall.State.ACTIVE || new == LiveCall.State.HOLDING) clockMs() else null,
            isOnPhone = state.onPhone, isBlocked = blocked, hold = holdOf(state), isElsewhere = state.owner == CallState.Owner.OWNER_OTHER,
        )
        if (rings) ring(id, state.address)
    }

    private fun reason(state: CallState, call: LiveCall): CallEnd {
        val rang = call.isIncoming && call.state == LiveCall.State.RINGING
        return when (state.endReason) {
            CallState.EndReason.ANSWERED_ELSEWHERE -> CallEnd.ANSWERED_ELSEWHERE
            CallState.EndReason.REJECTED, CallState.EndReason.LOCAL -> if (rang) CallEnd.DECLINED_ELSEWHERE else CallEnd.REMOTE
            CallState.EndReason.MISSED -> CallEnd.UNANSWERED
            CallState.EndReason.FAILED -> CallEnd.FAILED
            else -> if (rang) CallEnd.UNANSWERED else CallEnd.REMOTE
        }
    }

    // ------------------------------------------------------------ removing

    /** The call is over. */
    private fun finish(id: String, why: CallEnd) {
        val call = call(id) ?: return
        muting -= id
        dropHold(id)
        if (call.isHere) system.end(id, why)
        shown -= id
        timers.keys.filter { it.second == id }.forEach { timers.remove(it)?.cancel() }
        // While it is being asked, the answer tells.
        if (Kind.REJECT to id !in requests) settleReject(id, if (rejectTexts[id]?.isSent == true) RejectOutcome.UNKNOWN else RejectOutcome.NOT_REJECTED)
        live.removeAll { it.id == id }
        // Another call may wait for this one to end.
        for (waiting in calls) if (waiting.isAnswering) sendAnswer(waiting.id)
    }

    private fun settleReject(id: String, outcome: RejectOutcome) {
        rejectTexts.remove(id)?.done?.invoke(outcome)
    }

    /** Removes a call without word from the phone. If the phone still has it, it comes back with the next snapshot. */
    private fun drop(id: String, why: CallEnd) {
        val callId = call(id)?.callId
        finish(id, why)
        callId?.let(tracker::forget)
        changed()
    }

    /** Ends it for this phone; it goes on, on the SIM phone. */
    private fun detach(id: String, why: CallEnd) {
        val call = call(id) ?: return
        edit(id) { copy(isAnswering = false) }
        cancel(Wait.ANSWER, id)
        dropHold(id)
        if (call.isHere) {
            leave(id)
            system.end(id, why)
        }
        changed()
    }

    /** Out of Telecom. */
    private fun leave(id: String) {
        edit(id) { copy(isHere = false, isHeldHere = false) }
        heldForOther -= id
        heldBySystem -= id
        shown -= id
    }

    /** The pairing is over, or another phone is used: nothing here can be true any more. */
    fun reset() {
        calls.forEach { finish(it.id, CallEnd.FAILED) }
        tracker = CallTracker()
        changed()
    }

    // ------------------------------------------------------------ connection

    /** [way]: where messages go; null: there is no connection. */
    fun linkChanged(way: TransportKind?) {
        audio.linkChanged(way)
        val connected = way != null
        if (connected == isConnected) return
        isConnected = connected
        lostTimers.forEach { it.cancel() }
        isLinkLost = !connected && live.isNotEmpty()
        lostTimers = if (connected) emptyList() else listOf(loop.later(timing.ringingGrace) { dropLost(onlyRinging = true) }, loop.later(timing.activeGrace) { dropLost(onlyRinging = false) })
        changed()
    }

    /** Calls placed here that the phone has not confirmed have their own deadlines. */
    private fun dropLost(onlyRinging: Boolean) {
        if (isConnected) return
        for (call in calls) if (call.callId != null && (!onlyRinging || (call.state == LiveCall.State.RINGING && !call.isEnding))) {
            drop(call.id, if (call.isIncoming && call.state == LiveCall.State.RINGING) CallEnd.UNANSWERED else CallEnd.FAILED)
        }
    }

    // ------------------------------------------------------------ requests to the phone

    /** [done] gets null for an Ack, otherwise what went wrong. */
    private fun send(timeoutMs: Long = timing.request, fill: Envelope.Builder.() -> Unit, done: (LinkFailure?) -> Unit) =
        ask(Envelope.newBuilder().apply(fill), timeoutMs) { result -> done(result.exceptionOrNull()?.let { it as? LinkFailure ?: LinkFailure(LinkFailure.Kind.CONNECTION_LOST) }) }

    private fun problem(code: ProtoError.Code?, other: CallProblem) = when (code) {
        ProtoError.Code.PERMISSION_DENIED -> CallProblem.NOT_ALLOWED
        ProtoError.Code.BUSY -> CallProblem.BUSY
        else -> other
    }

    private fun sendAnswer(id: String) {
        val call = call(id) ?: return
        val callId = call.callId ?: return
        if (call.state != LiveCall.State.RINGING) return
        // Two at once: this one waits until the other has ended, or that one is put on hold for it.
        val holds = canHoldOther(call)
        if (!holds && hasOther(id)) return
        if (!requests.add(Kind.ANSWER to id)) return
        send(fill = { setAnswerCall(AnswerCall.newBuilder().setCallId(callId).setHoldOthers(holds)) }) { failure ->
            requests -= Kind.ANSWER to id
            when {
                failure == null || failure.kind != LinkFailure.Kind.REMOTE -> Unit // the next snapshot tells, or the deadline passes
                failure.isRemote(ProtoError.Code.NOT_FOUND) -> finish(id, CallEnd.REMOTE)
                // Until it works or the deadline passes.
                failure.isRemote(ProtoError.Code.INTERNAL) -> loop.later(timing.tryAgain) { if (call(id)?.isAnswering == true) sendAnswer(id) }
                call(id)?.isAnswering == true -> {
                    failHolds()
                    detach(id, CallEnd.FAILED)
                    onProblem(problem(failure.code, CallProblem.ANSWER_FAILED))
                }
            }
            changed()
        }
    }

    private fun sendEnd(id: String, attempt: Int = 1, mayReject: Boolean = true) {
        val call = call(id) ?: return
        val callId = call.callId ?: return
        if (!call.isEnding) return
        val isReject = mayReject && call.isIncoming && call.state == LiveCall.State.RINGING
        val request = (if (isReject) Kind.REJECT else Kind.END) to id
        if (!requests.add(request)) return
        val text = if (isReject) rejectTexts[id] else null
        text?.isSent = true
        send(fill = {
            if (!isReject) {
                setEndCall(EndCall.newBuilder().setCallId(callId))
            } else {
                setRejectCall(RejectCall.newBuilder().setCallId(callId).also { if (text != null) it.setMessage(text.message).clientMessageId = text.clientId })
            }
        }) { failure ->
            requests -= request
            ended(id, isReject, attempt, mayReject, failure)
            // Over while it was asked, and no answer.
            if (isReject && call(id) == null) settleReject(id, RejectOutcome.UNKNOWN)
            changed()
        }
    }

    private fun ended(id: String, isReject: Boolean, attempt: Int, mayReject: Boolean, failure: LinkFailure?) {
        when {
            failure == null -> if (isReject) settleReject(id, RejectOutcome.REJECTED)
            // Sent again with the next snapshot; after the grace time the call is dropped here.
            failure.kind != LinkFailure.Kind.REMOTE -> Unit
            failure.isRemote(ProtoError.Code.NOT_FOUND) -> {
                if (isReject) settleReject(id, RejectOutcome.NOT_REJECTED)
                finish(id, CallEnd.REMOTE)
            }
            failure.isRemote(ProtoError.Code.INTERNAL) && attempt < TRIES -> loop.later(timing.tryAgain) { sendEnd(id, attempt + 1, mayReject) }
            else -> {
                if (isReject) settleReject(id, RejectOutcome.NOT_REJECTED)
                val call = call(id) ?: return
                if (isReject && call.state != LiveCall.State.RINGING) return // EndCall is on its way instead
                // Another device answered it: declining here does not end its call.
                if (isReject && call.isElsewhere) {
                    edit(id) { copy(isEnding = false) }
                    return
                }
                if (isReject && failure.isRemote(ProtoError.Code.INVALID_ARGUMENT)) return sendEnd(id, mayReject = false)
                edit(id) { copy(isEnding = false, endFailed = true) }
                onProblem(problem(failure.code, CallProblem.CONTROL_FAILED))
            }
        }
    }

    /** Another call that is live (and not about to end). */
    private fun hasOther(id: String, includingEnding: Boolean = true) = live.any { it.id != id && it.state != LiveCall.State.RINGING && (includingEnding || !it.isEnding) }

    /** The one call that is in the way is of this phone, and the SIM phone can put it on hold. */
    private fun canHoldOther(call: LiveCall): Boolean {
        val other = live.filter { it.id != call.id && it.state != LiveCall.State.RINGING }.singleOrNull() ?: return false
        return call.hold == LiveCall.Hold.READY && other.isHere && other.state == LiveCall.State.ACTIVE && !other.isMoving
    }

    private fun answered(id: String) {
        edit(id) { copy(isAnswering = false) }
        cancel(Wait.ANSWER, id)
    }

    // ------------------------------------------------------------ placing

    /** From the keypad, a conversation, the history. Null: it was refused at once, and why was told. */
    fun place(number: String, subscription: Int): String? {
        EmergencyNumbers.problem(number)?.let { return refuse(it) }
        // The phone would refuse it, after the system had put the other one on hold.
        if (live.any { it.isCarried }) return refuse(CallProblem.BUSY)
        val id = newId()
        val cleaned = Addresses.cleaned(number)
        live += LiveCall(id, null, cleaned, subscription, isIncoming = false, LiveCall.State.DIALING, isHere = true)
        shown[id] = ShownState.DIALING
        after(timing.system, Wait.SYSTEM, id) { refusedBySystem(id) }
        system.start(id, cleaned, nameOf(cleaned))
        changed()
        return id
    }

    private fun refuse(problem: CallProblem): String? {
        onProblem(problem)
        return null
    }

    private fun refusedBySystem(id: String) {
        cancel(Wait.SYSTEM, id)
        val call = call(id) ?: return
        if (taking == id) {
            taking = null
            leave(id)
            // Nobody would carry its sound.
            call.callId?.let { callId -> send(timing.move, { setMoveCall(MoveCall.newBuilder().setCallId(callId).setTarget(MoveCall.Target.PHONE)) }) {} }
            onProblem(CallProblem.SYSTEM)
        } else if (call.callId == null) {
            finish(id, CallEnd.FAILED)
            if (!call.isEnding) onProblem(CallProblem.SYSTEM)
        } else {
            // It still rings on the SIM phone.
            leave(id)
        }
        changed()
    }

    private fun transmit(id: String, began: Long = loop.nowMs(), sent: Boolean = false) {
        val call = call(id) ?: return
        if (call.callId != null) return
        fun again(ms: Long, sent: Boolean) = loop.later(ms) { transmit(id, began, sent) }
        // Hung up: nothing is sent any more. If the phone has it already, its CallState is answered with EndCall.
        if (call.isEnding) {
            if (sent) expectFirstState(id) else finish(id, CallEnd.LOCAL)
            return changed()
        }
        val passed = loop.nowMs() - began
        if (!isConnected) {
            if (passed < (if (sent) timing.place else timing.connect)) again(timing.poll, sent) else failPlacing(id, CallProblem.NOT_CONNECTED)
            return
        }
        send(fill = { setPlaceCall(PlaceCall.newBuilder().setAddress(call.number).setSubscriptionId(call.subscription).setClientCallId(id)) }) { failure ->
            val took = loop.nowMs() - began
            when {
                failure == null -> expectFirstState(id)
                failure.isRemote(ProtoError.Code.INTERNAL) && took < timing.connect -> again(timing.tryAgain, sent)
                failure.kind == LinkFailure.Kind.REMOTE -> failPlacing(id, problem(failure.code, CallProblem.REFUSED))
                failure.kind == LinkFailure.Kind.NOT_CONNECTED -> if (took < timing.connect) again(timing.poll, sent) else failPlacing(id, CallProblem.NOT_CONNECTED)
                // The phone may have it: the same id again is safe, and it answers Ack.
                else -> if (took < timing.place) again(timing.poll, true) else failPlacing(id, CallProblem.NOT_CONFIRMED)
            }
            changed()
        }
    }

    private fun expectFirstState(id: String) {
        val call = call(id) ?: return
        if (call.callId != null) return
        after(if (call.isEnding) timing.activeGrace else timing.firstState, Wait.FIRST_STATE, id) { if (call(id)?.callId == null) failPlacing(id, CallProblem.NOT_CONFIRMED) }
    }

    private fun failPlacing(id: String, problem: CallProblem) {
        val call = call(id) ?: return
        if (call.callId != null) return
        finish(id, CallEnd.FAILED)
        changed()
        if (call.isHere) onProblem(problem)
    }

    // ------------------------------------------------------------ from the screens

    /** The call that rings is answered; another one here is put on hold for it ([holding]) or ended. */
    fun answer(id: String, holding: Boolean = true) {
        val call = call(id) ?: return
        if (!call.isHere || call.state != LiveCall.State.RINGING) return
        val others = live.filter { it.id != id && it.isCarried && it.state != LiveCall.State.HOLDING }
        if (others.isNotEmpty() && holding && !canHoldOther(call)) return onProblem(CallProblem.HOLD_FAILED)
        if (!holding) others.forEach { beginEnding(it.id) }
        performAnswer(id)
    }

    /** Hangs up or rejects. */
    fun end(id: String) = beginEnding(id)

    /** Whether a text may go with the rejection of this call: a number of at least seven digits, not withheld, not a name, not an emergency number. */
    fun canRejectWithText(call: LiveCall): Boolean =
        call.isIncoming && call.state == LiveCall.State.RINGING && call.callId != null && !call.isEnding && !call.isAnswering && canText(call.number)

    /** Rejects a ringing call; the phone then sends the text to its caller. Only by the user's touch. False: not possible any more. */
    fun reject(id: String, message: String, clientId: String, done: (RejectOutcome) -> Unit): Boolean {
        val call = call(id) ?: return false
        if (!canRejectWithText(call)) return false
        rejectTexts[id] = RejectText(message, clientId, done)
        beginEnding(id)
        return true
    }

    fun setMuted(id: String, muted: Boolean) {
        val callId = call(id)?.takeIf { it.isHere }?.callId ?: return
        // Silent at once; heard again only when the phone agreed. If it does not, everything is as it was.
        if (muted) muting += id else muting -= id
        updateAudio()
        onChange()
        send(fill = { setSetMuted(SetMuted.newBuilder().setCallId(callId).setMuted(muted)) }) { failure ->
            if (failure == null) edit(id) { copy(isMuted = muted) } else if (call(id) != null) onProblem(CallProblem.CONTROL_FAILED)
            if (muted) muting -= id
            changed()
        }
    }

    fun playTones(id: String, digits: String) {
        val callId = call(id)?.takeIf { it.isHere }?.callId ?: return
        send(fill = { setSendDtmf(SendDtmf.newBuilder().setCallId(callId).setDigits(digits)) }) { failure -> if (failure != null && call(id) != null) onProblem(CallProblem.CONTROL_FAILED) }
    }

    // ------------------------------------------------------------ two calls (calls.md)

    /** The call that rings here while another one of this phone goes on. */
    val waiting: LiveCall? get() = if (live.any { it.isCarried }) live.firstOrNull { it.isHere && it.state == LiveCall.State.RINGING && !it.isAnswering } else null

    /** Whether this call rings, and the other one can be put on hold for it. */
    fun canAnswerHolding(call: LiveCall): Boolean = call.isHere && call.state == LiveCall.State.RINGING && canHoldOther(call)

    /** Of two calls of this phone one talks, and the other can be taken back for it. */
    val canSwap: Boolean
        get() {
            val here = live.filter { it.isCarried }
            return here.size == 2 && holdWishes.isEmpty() && here.any { it.state == LiveCall.State.ACTIVE } && here.any { it.state == LiveCall.State.HOLDING && it.hold == LiveCall.Hold.READY }
        }

    fun canHold(call: LiveCall): Boolean =
        call.isCarried && call.hold == LiveCall.Hold.READY && !call.isEnding && !call.isMoving && call.id !in holdWishes &&
            if (call.state == LiveCall.State.ACTIVE) live.none { it.id != call.id && it.state == LiveCall.State.HOLDING } else call.state == LiveCall.State.HOLDING

    /** Puts it on hold or takes it back; with another one that talks, they are swapped. */
    fun setHeld(id: String, held: Boolean) {
        val call = call(id) ?: return
        if (!canHold(call)) return onProblem(if (call.hold == LiveCall.Hold.NOT_AVAILABLE) CallProblem.HOLD_NOT_AVAILABLE else CallProblem.HOLD_FAILED)
        heldForOther -= id
        heldBySystem -= id
        edit(id) { copy(isHeldHere = false) }
        if (!held) live.firstOrNull { it.id != id && it.isCarried && it.state == LiveCall.State.ACTIVE }?.let { wish(it.id, true) }
        wish(id, held)
    }

    fun swap() {
        if (canSwap) live.firstOrNull { it.isCarried && it.state == LiveCall.State.HOLDING }?.let { setHeld(it.id, false) }
    }

    private fun wish(id: String, held: Boolean) {
        val call = call(id) ?: return
        if (call.callId == null || call.isEnding || (call.state != LiveCall.State.ACTIVE && call.state != LiveCall.State.HOLDING)) return
        if ((call.state == LiveCall.State.HOLDING) == held) {
            // As the phone says; or the user changed his mind before anything was done.
            dropHold(id)
            return changed()
        }
        holdWishes[id] = held
        edit(id) { copy(isSwitching = true) }
        after(timing.answer, Wait.HOLD, id) {
            failHolds()
            changed()
            onProblem(CallProblem.HOLD_FAILED)
        }
        // Silent at once; heard again when the phone says so.
        settleSoon()
        changed()
    }

    /** Everything that was asked for in one go is here. */
    private fun settleSoon() = loop.later(timing.together) { settle() }

    private fun settle() {
        val waiting = live.filter { it.isAnswering && it.state == LiveCall.State.RINGING }
        waiting.forEach { sendAnswer(it.id) }
        val back = holdWishes.entries.firstOrNull { !it.value }?.key
        // The other one goes on hold with it.
        if (back != null) sendHold(back, false) else if (waiting.isEmpty()) holdWishes.keys.firstOrNull()?.let { sendHold(it, true) }
    }

    private fun sendHold(id: String, held: Boolean) {
        val callId = call(id)?.callId ?: return
        if (holdWishes[id] != held || !requests.add(Kind.HOLD to id)) return
        send(fill = { setHoldCall(HoldCall.newBuilder().setCallId(callId).setHeld(held)) }) { failure ->
            requests -= Kind.HOLD to id
            when {
                failure == null || failure.kind != LinkFailure.Kind.REMOTE -> Unit // its state tells, or the deadline passes
                failure.isRemote(ProtoError.Code.NOT_FOUND) -> finish(id, CallEnd.REMOTE)
                failure.isRemote(ProtoError.Code.INTERNAL) -> loop.later(timing.tryAgain) { sendHold(id, held) }
                else -> {
                    // A call that Android holds here anyway, for another app's call: nothing that the user could do.
                    val bySystem = call(id)?.isHeldHere == true
                    failHolds()
                    if (!bySystem) onProblem(if (failure.isRemote(ProtoError.Code.PERMISSION_DENIED)) CallProblem.HOLD_NOT_AVAILABLE else problem(failure.code, CallProblem.HOLD_FAILED))
                }
            }
            changed()
        }
    }

    private fun dropHold(id: String) {
        holdWishes.remove(id)
        edit(id) { copy(isSwitching = false) }
        cancel(Wait.HOLD, id)
    }

    /** Everything stays as it was. */
    private fun failHolds() = holdWishes.keys.toList().forEach(::dropHold)

    // ------------------------------------------------------------ what Telecom is told

    private fun shownState(call: LiveCall) = when {
        call.isHeldHere -> ShownState.HOLDING
        call.state == LiveCall.State.RINGING -> ShownState.RINGING
        call.state == LiveCall.State.DIALING -> ShownState.DIALING
        call.state == LiveCall.State.HOLDING -> ShownState.HOLDING
        else -> ShownState.ACTIVE
    }

    private fun isShownWrong(call: LiveCall) = call.isHere && !call.isEnding && call.id in shown && taking != call.id && shown[call.id] != shownState(call)

    /** Both calls of a swap come in a moment: first what goes on hold. */
    private fun tell() {
        for (call in calls) if (isShownWrong(call)) {
            val before = shown.getValue(call.id)
            if (before == ShownState.RINGING || before == ShownState.DIALING || shownState(call) == ShownState.HOLDING) tell(call)
        }
        if (isTelling || live.none(::isShownWrong)) return
        isTelling = true
        loop.later(timing.together) {
            isTelling = false
            live.filter(::isShownWrong).sortedBy { if (shownState(it) == ShownState.HOLDING) 0 else 1 }.forEach(::tell)
        }
    }

    private fun tell(call: LiveCall) {
        val state = shownState(call)
        shown[call.id] = state
        system.show(call.id, state)
    }

    // ------------------------------------------------------------ moving (calls.md, Going on with a call on the other phone)

    /** The user goes on with the call on the SIM phone. The call itself is not touched. */
    fun giveToPhone(id: String) {
        val call = call(id) ?: return
        val callId = call.callId ?: return
        if (!call.isCarried || call.isMoving || call.isEnding) return
        edit(id) { copy(isMoving = true) }
        changed()
        send(timing.move, { setMoveCall(MoveCall.newBuilder().setCallId(callId).setTarget(MoveCall.Target.PHONE)) }) { failure ->
            if (failure == null) {
                handedOver(id)
            } else if (failure.isRemote(ProtoError.Code.UNSUPPORTED)) {
                // An older phone takes the sound back by itself when there is none here.
                if (call(id)?.isMuted == true) send(timing.move, { setSetMuted(SetMuted.newBuilder().setCallId(callId).setMuted(false)) }) {}
                handedOver(id)
            } else if (call(id) != null) {
                edit(id) { copy(isMoving = false) }
                if (call(id)?.isHere == true) onProblem(CallProblem.MOVE_FAILED)
            }
            changed()
        }
    }

    private fun handedOver(id: String) {
        val call = call(id) ?: return
        if (call.callId == null || call.isEnding) return
        edit(id) { copy(isMoving = false, isOnPhone = true, isMuted = false) }
        muting -= id
        // Without EndCall: it goes on there.
        if (call.isHere) detach(id, CallEnd.ANSWERED_ELSEWHERE)
    }

    /** Whether a call of the SIM phone may be taken here. Never one with an emergency number. */
    fun canTake(call: LiveCall): Boolean =
        !call.isHere && call.callId != null && call.state != LiveCall.State.RINGING && !call.isEnding && !call.isMoving && isConnected && !EmergencyNumbers.contains(call.number) && !hasOther(call.id)

    /** The user takes it (back) to this phone, by a touch in the app. */
    fun takeHere(id: String) {
        val call = call(id) ?: return
        val callId = call.callId ?: return
        if (!canTake(call)) return onProblem(CallProblem.MOVE_FAILED)
        edit(id) { copy(isMoving = true) }
        changed()
        send(timing.move, { setMoveCall(MoveCall.newBuilder().setCallId(callId).setTarget(MoveCall.Target.REMOTE)) }) { failure ->
            // An older phone (UNSUPPORTED) never knew that it had it.
            if (failure != null && !failure.isRemote(ProtoError.Code.UNSUPPORTED)) {
                if (call(id) != null) {
                    edit(id) { copy(isMoving = false) }
                    onProblem(CallProblem.MOVE_FAILED)
                }
            } else if (call(id)?.callId == callId) {
                // Telecom has ended the call with the old id.
                val fresh = newId()
                edit(id) { copy(id = fresh, isMoving = false, isOnPhone = false) }
                taking = fresh
                after(timing.system, Wait.SYSTEM, fresh) { refusedBySystem(fresh) }
                call(fresh)?.let { system.start(fresh, it.number, nameOf(it.number)) }
            }
            changed()
        }
    }

    private fun beginEnding(id: String) {
        val call = call(id) ?: return
        dropHold(id)
        edit(id) { copy(isEnding = true, endFailed = false, isAnswering = false) }
        // At once, also when the phone cannot be reached: the system must not keep it on the screen.
        if (call.isHere) {
            leave(id)
            system.end(id, CallEnd.LOCAL)
        }
        cancel(Wait.ANSWER, id)
        if (timers.containsKey(Wait.FIRST_STATE to id)) expectFirstState(id)
        // Not sent yet: the next look at it ends it.
        sendEnd(id)
        changed()
    }

    // ------------------------------------------------------------ timers

    private fun after(ms: Long, wait: Wait, id: String, body: () -> Unit) {
        cancel(wait, id)
        timers[wait to id] = loop.later(ms) {
            timers.remove(wait to id)
            body()
        }
    }

    private fun cancel(wait: Wait, id: String) {
        timers.remove(wait to id)?.cancel()
    }

    // ------------------------------------------------------------ from Telecom

    private fun performAnswer(id: String) {
        val call = call(id) ?: return system.end(id, CallEnd.FAILED)
        if (!call.isHere) return system.end(id, CallEnd.FAILED)
        if (call.state != LiveCall.State.RINGING || call.isAnswering) return
        val mustWait = hasOther(id)
        if (hasOther(id, includingEnding = false) && !canHoldOther(call)) {
            // Not while another call is in the way. It goes on ringing on the SIM phone.
            detach(id, CallEnd.FAILED)
            return onProblem(CallProblem.BUSY)
        }
        edit(id) { copy(isAnswering = true) }
        after(timing.answer, Wait.ANSWER, id) {
            failHolds()
            detach(id, CallEnd.FAILED)
            onProblem(CallProblem.ANSWER_FAILED)
        }
        // Whether the other one ends or goes on hold may come in the same moment.
        if (mustWait) settleSoon() else sendAnswer(id)
        changed()
    }

    private inner class SystemEvents : CallSystem.Events {
        override fun onStarted(id: String) {
            cancel(Wait.SYSTEM, id)
            val call = call(id) ?: return system.end(id, CallEnd.REMOTE) // ended meanwhile
            if (id == taking) {
                taking = null
                edit(id) { copy(isHere = true) }
                val now = call(id) ?: return
                shown[id] = ShownState.DIALING
                tell(now)
                return changed()
            }
            if (call.callId == null && !call.isIncoming) transmit(id)
            changed()
        }

        override fun onRefused(id: String) = refusedBySystem(id)

        override fun onAnswer(id: String) = performAnswer(id)

        override fun onEnd(id: String) = beginEnding(id)

        override fun onHold(id: String, held: Boolean) {
            val call = call(id) ?: return
            if (!call.isHere) return
            if (!held) {
                edit(id) { copy(isHeldHere = false) }
                heldForOther -= id
                heldBySystem -= id
                wish(id, false)
                return changed()
            }
            shown[id] = ShownState.HOLDING
            system.show(id, ShownState.HOLDING)
            // For another call of ours: the SIM phone does that by itself.
            if (call.state == LiveCall.State.HOLDING || live.any { it.id != id && it.isHere && (it.state == LiveCall.State.ACTIVE || it.isAnswering) }) return
            // At once: whoever has the sound of this phone now does not wait for the SIM phone, which may not be able to hold it.
            edit(id) { copy(isHeldHere = true) }
            heldBySystem += id
            if (hasOtherCall) heldForOther += id
            if (call.hold == LiveCall.Hold.READY) wish(id, true) else changed()
        }

        override fun onMute(muted: Boolean) {
            talking?.let { if (it.isMuted != muted) setMuted(it.id, muted) }
        }

        override fun onTones(id: String, digits: String) = playTones(id, digits)

        override fun onSilence(id: String) = Unit

        override fun onSound(active: Boolean) = if (active) audio.sessionActivated() else audio.sessionDeactivated()

        override fun onOutputs(outputs: SoundOutputs) = Unit

        override fun onOtherCall(there: Boolean) {
            if (there == hasOtherCall) return
            hasOtherCall = there
            if (there) {
                heldForOther += heldBySystem
                for (id in heldBySystem) edit(id) { copy(isHeldHere = true) }
            } else if (heldForOther.isNotEmpty()) {
                loop.later(timing.resume) { if (!hasOtherCall) resumeAfterOther() }
            }
            changed()
        }
    }

    /** Android held it for a call of its own, which is over. Never one that the user put on hold. */
    private fun resumeAfterOther() {
        val candidates = heldForOther.toSet()
        heldForOther.clear()
        heldBySystem -= candidates
        for (call in calls) if (call.id in candidates && call.isHeldHere) edit(call.id) { copy(isHeldHere = false) }
        val talks = live.any { it.isCarried && it.id !in candidates && it.state != LiveCall.State.HOLDING }
        val back = if (talks) null else live.firstOrNull { it.id in candidates && it.state == LiveCall.State.HOLDING }
        if (back != null) wish(back.id, false)
        changed()
    }

    companion object {
        private const val TRIES = 5

        /** calls.md. */
        fun canText(number: String): Boolean = Addresses.canReply(number) && Addresses.digits(number).length >= 7 && !EmergencyNumbers.contains(number)
    }
}
