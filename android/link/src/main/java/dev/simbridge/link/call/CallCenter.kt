package dev.simbridge.link.call

import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.CallSnapshot
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.EndReason
import dev.simbridge.protocol.v1.CallState.Hold
import dev.simbridge.protocol.v1.CallState.State
import dev.simbridge.protocol.v1.MoveCall
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * The calls of this phone and what the iPhone may do with them (`calls.md`). Free of Android types.
 *
 * Two sources:
 * - **Lines**: the state of each SIM from telephony, and of the whole phone from Telecom. Needs READ_PHONE_STATE only.
 *   A call has no name there; it is inferred from the changes of its SIM. Not known: whether an outgoing call was
 *   answered, who ended a call, and what became of a second call. Nothing can be put on hold.
 * - **Service**: the InCallService, once the user allowed it (MANAGE_ONGOING_CALLS). Every call has its own object.
 *   While it has calls it is the only source; a call that the lines reported first keeps its id.
 *
 * Not thread-safe: use from one thread. Holds numbers in memory only.
 */
internal class CallCenter(
    private val control: CallControl,
    private val clock: LinkClock,
    private val wallClockMs: () -> Long,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    /** Whether the iPhone's voice may be heard in a call. */
    private val muteUplink: (callId: String, muted: Boolean) -> Unit = { _, _ -> },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private class Live(val id: String, val clientId: String, var incoming: Boolean) {
        var state = State.STATE_UNSPECIFIED
        var address = ""
        var subscription = 0
        var connectedAtMs = 0L
        var reason = EndReason.END_REASON_UNSPECIFIED
        var sequence = 0L
        var service: ServiceCall? = null

        /** False: it was in progress when we first looked. */
        var directionKnown = true
        var rejected = false

        /** When the iPhone last asked to end it, 0 = never. */
        var endAskedMs = 0L

        /** As the iPhone wants it. */
        var muted = false

        /** It goes on on this phone: MoveCall, the user here, or an emergency call. Its sound is not for an iPhone. */
        var onPhone = false

        /** Help must never be silenced, carried or given away. */
        var emergency = false
        var checkedAddress = ""
        var emergencyTold = false

        /** We muted the phone in this call. That is phone-wide, so it must not outlive the call. */
        var phoneMuted = false

        /** Android can put it on hold. */
        var canHold = false

        /** What the iPhone was told about that. */
        var toldHold = Hold.HOLD_UNSPECIFIED

        /** When the iPhone asked to hold it or take it back, and Android has not done it yet; 0 = not. And which. */
        var holdAskedMs = 0L
        var holdAsked = false

        val rings get() = state == State.RINGING
        val talks get() = state == State.ACTIVE || state == State.DIALING
    }

    private class Line {
        var state = LineState.IDLE
        var ringing: Live? = null
        var foreground: Live? = null

        /** Ringing in telephony but not in Telecom, which may still block it: its number. */
        var unscreened: String? = null

        /** The service told about what is on this line; wait until it is idle. */
        var quiet = false
    }

    private class Placed(val peer: String, val clientId: String, val subscription: Int, val address: String, val atMs: Long) {
        var claimed = false
    }

    /** An emergency call was begun on this phone, or came to it. */
    var onEmergency: () -> Unit = {}

    /** An iPhone ([peerTag]) takes a call: called before Android is asked to answer or dial it. A call id, or the iPhone's own one for a call that has none yet. */
    var onTaking: (peer: String, callId: String, clientCallId: String) -> Unit = { _, _, _ -> }

    /** Android refused what [onTaking] announced. */
    var onNotTaken: () -> Unit = {}

    /** Gets every change of a call. [ownerOf] tells, during the call, which device has it. */
    var onChanged: (CallState) -> Unit = {}

    /** The device ([peerTag]) that has a call now, or none: from its claim on (`several.md`). Same thread. */
    var onOwner: (callId: String, peer: String?) -> Unit = { _, _ -> }

    private val live = LinkedHashMap<String, Live>()

    /** Which paired device has a call ([peerTag]): it answered, placed or took it. Kept until the end of the call has been told. */
    private val owners = HashMap<String, String>()
    private val lines = HashMap<Int, Line>()
    private var phone = LineState.IDLE

    /** Null: a call that the iPhone does not see (yet, or any more). */
    private val serviceCalls = IdentityHashMap<ServiceCall, Live?>()
    private val finished: MutableSet<ServiceCall> = Collections.newSetFromMap(IdentityHashMap())
    private val placed = ArrayList<Placed>()
    private var tonesUntilMs = 0L
    private var silence = PhoneSilence.NONE

    fun snapshot(): CallSnapshot = CallSnapshot.newBuilder().addAllCalls(live.values.map(::message)).build()

    // ------------------------------------------------------------ source: lines

    /** Telecom's view of the whole phone. Rings only for calls that were not blocked or screened out. */
    fun onPhoneState(state: LineState) {
        phone = state
        if (state != LineState.RINGING || serviceCalls.isNotEmpty()) return
        for ((subscription, line) in lines) {
            val number = line.unscreened ?: continue
            line.unscreened = null
            if (line.state == LineState.RINGING && !line.quiet) line.ringing = startRinging(subscription, number)
        }
    }

    /** [number] is the caller's while ringing; empty without READ_CALL_LOG or when withheld. */
    fun onLineState(subscription: Int, state: LineState, number: String) {
        val known = lines[subscription]
        val line = known ?: Line().also { lines[subscription] = it }
        line.state = state
        if (state == LineState.IDLE) return idle(line)
        if (serviceCalls.isNotEmpty()) line.quiet = true
        if (line.quiet) return
        if (state == LineState.RINGING) ringing(subscription, line, number) else offHook(subscription, line, firstLook = known == null)
    }

    /** SIMs that are gone take their calls with them. */
    fun onSubscriptions(active: Set<Int>) {
        for (gone in lines.keys - active) lines.remove(gone)?.let(::idle)
    }

    private fun idle(line: Line) {
        line.quiet = false
        line.unscreened = null
        line.ringing?.let { end(it, if (it.rejected) EndReason.REJECTED else EndReason.MISSED) }
        line.foreground?.let { end(it, if (it.endAskedMs != 0L) EndReason.LOCAL else EndReason.END_REASON_UNSPECIFIED) }
        line.ringing = null
        line.foreground = null
    }

    private fun ringing(subscription: Int, line: Line, number: String) {
        val call = line.ringing
        when {
            call == null && phone != LineState.RINGING -> line.unscreened = number.ifEmpty { line.unscreened.orEmpty() }
            call == null -> line.ringing = startRinging(subscription, number)
            number.isEmpty() || number == call.address -> Unit
            call.address.isEmpty() -> {
                call.address = number
                changed(call)
            }
            else -> { // another caller, and we missed the end of the first
                end(call, EndReason.MISSED)
                line.ringing = startRinging(subscription, number)
            }
        }
    }

    private fun startRinging(subscription: Int, number: String) =
        begin(Live(newId(), "", incoming = true), State.RINGING, number, subscription)

    private fun offHook(subscription: Int, line: Line, firstLook: Boolean) {
        val unscreened = line.unscreened
        val rang = line.ringing
        line.unscreened = null
        line.ringing = null
        when {
            // Answered, rejected or given up: with a call in progress Android says the same each time.
            rang != null && line.foreground != null -> end(rang, EndReason.END_REASON_UNSPECIFIED)
            rang != null -> {
                rang.state = State.ACTIVE
                rang.connectedAtMs = wallClockMs()
                line.foreground = rang
                changed(rang)
            }
            line.foreground != null -> Unit
            unscreened != null -> {
                val call = Live(newId(), "", incoming = true).apply { connectedAtMs = wallClockMs() }
                line.foreground = begin(call, State.ACTIVE, unscreened, subscription)
            }
            firstLook -> {
                val call = Live(newId(), "", incoming = false).apply { directionKnown = false }
                line.foreground = begin(call, State.ACTIVE, "", subscription)
            }
            else -> {
                val mine = placed.lastOrNull { waits(it) && it.subscription == subscription }
                line.foreground = begin(outgoing(mine), State.DIALING, mine?.address.orEmpty(), subscription)
            }
        }
    }

    // ------------------------------------------------------------ source: service

    /** A call was added or changed. */
    fun onServiceCall(service: ServiceCall, info: CallInfo) {
        if (serviceCalls.isEmpty()) {
            for (line in lines.values) {
                line.unscreened = null
                line.quiet = line.state != LineState.IDLE
            }
        }
        val call = serviceCalls[service]
        if (call != null) return update(call, info)
        serviceCalls[service] = null
        if (info.state == null || info.state == State.ENDED || service in finished) return

        val known = adopt(info)
        if (known != null) {
            known.service = service
            serviceCalls[service] = known
            return update(known, info)
        }
        val mine = if (info.incoming) null else placed.lastOrNull { p ->
            waits(p) && (info.subscriptionId == 0 || info.subscriptionId == p.subscription) &&
                (info.address.isEmpty() || PhoneNumbers.same(info.address, p.address))
        }
        val fresh = if (mine != null) outgoing(mine) else Live(newId(), "", info.incoming)
        fresh.service = service
        fresh.emergency = info.emergency
        fresh.canHold = info.canHold
        serviceCalls[service] = fresh
        if (info.state == State.ACTIVE || info.state == State.HOLDING) fresh.connectedAtMs = info.connectedAtMs
        val subscription = info.subscriptionId.takeIf { it != 0 } ?: mine?.subscription ?: 0
        begin(fresh, info.state, info.address.ifEmpty { mine?.address.orEmpty() }, subscription)
    }

    fun onServiceCallRemoved(service: ServiceCall) {
        val call = serviceCalls.remove(service)
        finished.remove(service)
        if (call != null) end(call, serviceReason(call, EndReason.END_REASON_UNSPECIFIED))
    }

    /** The service stopped. Calls it did not report as removed stay with their line. */
    fun onServiceGone() {
        val left = serviceCalls.values.filterNotNull()
        serviceCalls.clear()
        finished.clear()
        for (call in left) {
            call.service = null
            call.canHold = false
            val line = lines[call.subscription]
            if (line == null || line.state == LineState.IDLE) {
                end(call, EndReason.END_REASON_UNSPECIFIED)
                continue
            }
            line.quiet = false
            if (call.state == State.RINGING && line.state == LineState.RINGING && line.ringing == null) line.ringing = call
            else if (call.state != State.RINGING && line.foreground == null) line.foreground = call
            else end(call, EndReason.END_REASON_UNSPECIFIED) // a line has room for one of each
        }
        tellHolds()
    }

    /** The call that the lines reported before the service did. */
    private fun adopt(info: CallInfo): Live? {
        val candidates = live.values.filter { c ->
            c.service == null && (!c.directionKnown || c.incoming == info.incoming) &&
                (c.subscription == info.subscriptionId || info.subscriptionId == 0 || c.subscription == 0) &&
                (c.state == State.RINGING || info.state != State.RINGING) // a call never rings again
        }
        val call = candidates.firstOrNull { PhoneNumbers.same(it.address, info.address) }
            ?: candidates.firstOrNull { it.address.isEmpty() || info.address.isEmpty() } ?: return null
        for (line in lines.values) {
            if (line.ringing === call) line.ringing = null
            if (line.foreground === call) line.foreground = null
        }
        return call
    }

    private fun update(call: Live, info: CallInfo) {
        if (info.state == State.ENDED) {
            call.service?.let {
                serviceCalls[it] = null
                finished.add(it)
            }
            return end(call, serviceReason(call, info.endReason))
        }
        val before = message(call)
        val talked = call.talks
        call.canHold = info.canHold
        if (!call.directionKnown) {
            call.directionKnown = true
            call.incoming = info.incoming
        }
        if (info.state != null) {
            if (info.state == State.ACTIVE && call.connectedAtMs == 0L) call.connectedAtMs = info.connectedAtMs.takeIf { it > 0 } ?: wallClockMs()
            if (info.state != call.state) call.holdAskedMs = 0
            call.state = info.state
        }
        if (info.address.isNotEmpty()) call.address = info.address
        if (info.subscriptionId != 0) call.subscription = info.subscriptionId
        if (info.emergency) call.emergency = true
        if (call.talks && !talked && live.size > 1) followMute()
        if (message(call) != before || holdOf(call) != call.toldHold || (call.emergency && !call.onPhone)) changed(call)
    }

    private fun serviceReason(call: Live, reason: EndReason): EndReason = when {
        call.rejected && reason != EndReason.REMOTE -> EndReason.REJECTED
        reason == EndReason.END_REASON_UNSPECIFIED && call.endAskedMs != 0L -> EndReason.LOCAL
        else -> reason
    }

    // ------------------------------------------------------------ calls

    private fun outgoing(mine: Placed?): Live {
        mine?.claimed = true
        return Live(newId(), mine?.clientId.orEmpty(), incoming = false).also { call ->
            if (mine != null) {
                owners[call.id] = mine.peer
                onOwner(call.id, mine.peer)
            }
        }
    }

    private fun waits(p: Placed) = !p.claimed && clock.nowMs() - p.atMs < CLAIM_MS

    private fun begin(call: Live, state: State, address: String, subscription: Int): Live {
        call.state = state
        call.address = address
        call.subscription = subscription
        live[call.id] = call
        changed(call)
        return call
    }

    private fun end(call: Live, reason: EndReason) {
        if (live.remove(call.id) == null) return
        if (call.phoneMuted) runCatching { call.service?.setMuted(false) }
        call.state = State.ENDED
        call.reason = reason
        changed(call)
        if (owners.remove(call.id) != null) onOwner(call.id, null)
        followMute()
    }

    private fun changed(call: Live) {
        protect(call)
        call.sequence++
        call.toldHold = holdOf(call)
        onChanged(message(call))
        // While help is on the line nothing of this phone's sound goes anywhere else.
        if (emergency()) live.values.filter { !it.onPhone }.forEach(::changed)
        tellHolds()
    }

    /** One call may change what can be done with the others. */
    private fun tellHolds() {
        live.values.firstOrNull { holdOf(it) != it.toldHold }?.let(::changed)
    }

    /** What holding can do for it now (`calls.md`, "Two calls"). */
    private fun holdOf(call: Live): Hold {
        val others = live.values.filter { it !== call }
        val possible = when (call.state) {
            State.ACTIVE -> call.canHold
            // Back means: the one that talks is put on hold.
            State.HOLDING -> others.filter { it.talks }.let { it.isEmpty() || makesRoom(it) }
            State.RINGING -> others.filter { !it.rings }.ifEmpty { return Hold.HOLD_NOT_NOW }.let(::makesRoom)
            State.DIALING -> return Hold.HOLD_NOT_NOW
            else -> return Hold.HOLD_UNSPECIFIED
        }
        return when {
            call.service == null -> Hold.HOLD_NOT_AVAILABLE
            possible && !emergency() && !call.onPhone -> Hold.HOLD_READY
            else -> Hold.HOLD_NOT_NOW
        }
    }

    /** Nobody who talks on this phone is put on hold. */
    private fun makesRoom(inTheWay: List<Live>) = inTheWay.singleOrNull()?.let { it.state == State.ACTIVE && it.canHold && !it.onPhone } == true

    private fun emergency() = live.values.any { it.emergency }

    private fun protect(call: Live) {
        if (call.address != call.checkedAddress) {
            call.checkedAddress = call.address
            if (call.address.isNotEmpty() && control.isEmergency(PhoneNumbers.normalize(call.address) ?: call.address)) call.emergency = true
        }
        if (call.emergency && !call.emergencyTold) {
            call.emergencyTold = true
            onEmergency()
        }
        if (call.id in live && emergency()) call.onPhone = true
        if (call.onPhone && owners.remove(call.id) != null) onOwner(call.id, null)
    }

    private fun message(call: Live): CallState = CallState.newBuilder()
        .setCallId(call.id).setState(call.state).setAddress(call.address).setSubscriptionId(call.subscription).setIncoming(call.incoming)
        .setConnectedAtMs(call.connectedAtMs).setEndReason(call.reason).setClientCallId(call.clientId).setSequence(call.sequence)
        .setOnPhone(call.onPhone).setHold(holdOf(call)).build()

    // ------------------------------------------------------------ requests

    fun answer(request: LinkRequest) = about(request, request.envelope.answerCall.callId) { call ->
        val service = call.service
        val others = live.values.any { it !== call && !it.rings }
        when {
            // The first that answered has it; the other is told so by its CallState, which went out before this.
            isOthers(request, call) -> request.error(ProtoError.Code.BUSY, OTHER_DEVICE)
            call.state == State.ACTIVE || call.state == State.HOLDING -> request.ack() // again, or answered on the phone
            // The call in progress is another device's: it is not put on hold or ended from here.
            others && live.values.any { it !== call && !it.rings && isOthers(request, it) } -> request.error(ProtoError.Code.BUSY, OTHER_DEVICE)
            !call.rings -> request.error(ProtoError.Code.INVALID_ARGUMENT, NOT_RINGING)
            others && !request.envelope.answerCall.holdOthers -> request.error(ProtoError.Code.BUSY, ANOTHER_CALL)
            others && service == null -> request.error(ProtoError.Code.PERMISSION_DENIED, NEEDS_SERVICE)
            others && emergency() -> request.error(ProtoError.Code.INVALID_ARGUMENT, EMERGENCY)
            others && holdOf(call) != Hold.HOLD_READY -> request.error(ProtoError.Code.BUSY, ANOTHER_CALL)
            service != null -> {
                taking(request, call) { service.answer() }
                request.ack()
            }
            !isAlone(call) -> request.error(ProtoError.Code.PERMISSION_DENIED, NEEDS_SERVICE)
            !lineIs(call, LineState.RINGING) -> request.error(ProtoError.Code.INTERNAL, CHANGING)
            else -> {
                taking(request, call) { control.answer() }
                request.ack()
            }
        }
    }

    /** Puts a call on hold, or takes it back. */
    fun hold(request: LinkRequest) {
        val hold = request.envelope.holdCall
        about(request, hold.callId) { call ->
            val service = call.service
            val now = clock.nowMs()
            when {
                isOthers(request, call) -> request.error(ProtoError.Code.BUSY, OTHER_DEVICE)
                service == null -> request.error(ProtoError.Code.PERMISSION_DENIED, NEEDS_SERVICE)
                emergency() -> request.error(ProtoError.Code.INVALID_ARGUMENT, EMERGENCY)
                call.state == (if (hold.held) State.HOLDING else State.ACTIVE) -> request.ack()
                call.state != (if (hold.held) State.ACTIVE else State.HOLDING) || call.onPhone -> request.error(ProtoError.Code.INVALID_ARGUMENT, "state")
                // On some networks holding a second time swaps the calls.
                call.holdAskedMs != 0L && call.holdAsked == hold.held && now - call.holdAskedMs < REPEAT_MS -> request.ack()
                holdOf(call) != Hold.HOLD_READY -> request.error(ProtoError.Code.BUSY, ANOTHER_CALL)
                hold.held && live.values.any { it.state == State.HOLDING } -> request.error(ProtoError.Code.BUSY, ANOTHER_CALL)
                else -> {
                    call.holdAskedMs = maxOf(1L, now)
                    call.holdAsked = hold.held
                    if (hold.held) service.hold() else taking(request, call, service::unhold)
                    request.ack()
                }
            }
        }
    }

    private fun taking(request: LinkRequest, call: Live, take: () -> Unit) {
        val mine = !emergency()
        val before = owners[call.id]
        if (mine) {
            onTaking(peerOf(request), call.id, "")
            claim(call, peerOf(request))
        }
        try {
            take()
        } catch (e: RuntimeException) {
            if (mine) {
                onNotTaken()
                if (call.id in live) setOwner(call, before)
            }
            throw e
        }
    }

    private fun peerOf(request: LinkRequest) = peerTag(request.session.peerStaticKey)

    /** Another device has the call; it alone may change it (`several.md`). */
    private fun isOthers(request: LinkRequest, call: Live) = owners[call.id].let { it != null && it != peerOf(request) }

    /** The device [peer] has the call from now on, and every device is told. Mute was the other device's wish. */
    private fun claim(call: Live, peer: String) {
        val before = owners[call.id]
        if (before == peer) return
        if (before != null && call.muted) {
            call.muted = false
            muteUplink(call.id, false)
            if (call.phoneMuted && !silence.mic && !silence.takenBack) runCatching { mutePhone(call, false) }
        }
        setOwner(call, peer)
    }

    private fun setOwner(call: Live, peer: String?) {
        if (owners[call.id] == peer) return
        if (peer == null) owners.remove(call.id) else owners[call.id] = peer
        onOwner(call.id, peer)
        changed(call)
    }

    /** Which device ([peerTag]) has the call now; null: none. Also while its end is told. */
    fun ownerOf(callId: String): String? = owners[callId]

    /** A caller that was rejected. [emergency]: also a call back after an emergency call, as far as it is known. */
    class Rejected(val address: String, val subscription: Int, val emergency: Boolean)

    /** [then]: it was rejected, just now or before. */
    fun reject(request: LinkRequest, then: (Rejected) -> Unit) = about(request, request.envelope.rejectCall.callId) { call ->
        if (call.state != State.RINGING || isOthers(request, call)) {
            // Answered in the meantime: whoever did that wants the call.
            request.error(ProtoError.Code.INVALID_ARGUMENT, NOT_RINGING)
        } else if (hangUp(request, call)) {
            then(Rejected(call.address, call.subscription, call.emergency))
        }
    }

    fun reject(request: LinkRequest) = reject(request) {}

    /** The network does not tell its number. Without full call control that cannot be known. */
    fun isWithheld(callId: String) = live[callId]?.let { it.service != null && it.address.isEmpty() } == true

    fun end(request: LinkRequest) = about(request, request.envelope.endCall.callId) { call ->
        // Only the phone itself may hang up on help.
        if (call.address.isNotEmpty() && control.isEmergency(PhoneNumbers.normalize(call.address) ?: call.address)) {
            request.error(ProtoError.Code.INVALID_ARGUMENT, EMERGENCY)
        } else {
            hangUp(request, call)
        }
    }

    private fun hangUp(request: LinkRequest, call: Live): Boolean {
        val service = call.service
        val ringing = call.state == State.RINGING
        val now = clock.nowMs()
        when {
            service != null -> if (ringing) service.reject() else service.end()
            // Without a name for the call, a second "end" might meet the next one.
            call.endAskedMs != 0L && now - call.endAskedMs < REPEAT_MS -> {
                request.ack()
                return true
            }
            // Android would choose which of two calls to end.
            !isAlone(call) -> return refuse(request, ProtoError.Code.PERMISSION_DENIED, NEEDS_SERVICE)
            !lineIs(call, if (ringing) LineState.RINGING else LineState.OFFHOOK) -> return refuse(request, ProtoError.Code.INTERNAL, CHANGING)
            !control.end() -> return refuse(request, ProtoError.Code.INTERNAL, "Android did not end it")
        }
        call.endAskedMs = maxOf(1L, now)
        if (ringing) call.rejected = true
        request.ack()
        return true
    }

    private fun refuse(request: LinkRequest, code: ProtoError.Code, detail: String): Boolean {
        request.error(code, detail)
        return false
    }

    private fun isAlone(call: Live) = live.size == 1 && call.subscription != 0

    /** Asks Android now, because the news of a change may still be on its way. */
    private fun lineIs(call: Live, state: LineState): Boolean =
        control.lines().let { now -> now[call.subscription] == state && now.all { it.key == call.subscription || it.value == LineState.IDLE } }

    fun place(request: LinkRequest) = guarded(request) {
        val place = request.envelope.placeCall
        val peer = peerTag(request.session.peerStaticKey)
        val now = clock.nowMs()
        placed.removeAll { now - it.atMs >= REMEMBER_MS }
        val address = PhoneNumbers.normalize(place.address)
        when {
            !CLIENT_ID.matches(place.clientCallId) -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, "client_call_id")
            placed.any { it.peer == peer && it.clientId == place.clientCallId } -> request.ack()
            address == null -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, "address")
            control.isEmergency(address) -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, EMERGENCY)
            place.subscriptionId < 0 -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, "subscription_id")
            live.isNotEmpty() || placed.any(::waits) || control.lines().values.any { it != LineState.IDLE } ->
                refuse(request, ProtoError.Code.BUSY, ANOTHER_CALL)
            else -> {
                val subscription = control.resolveSubscription(place.subscriptionId)
                if (subscription == null) {
                    request.error(ProtoError.Code.NOT_FOUND, "subscription_id")
                    return@guarded
                }
                // Before the call: if it fails halfway, a repeated request must not dial again.
                val entry = Placed(peer, place.clientCallId, subscription, address, now)
                placed += entry
                if (placed.size > MAX_PLACED) placed.removeAt(0)
                onTaking(peer, "", place.clientCallId)
                try {
                    control.place(subscription, address)
                } catch (e: RuntimeException) {
                    if (e is SecurityException) placed.remove(entry)
                    onNotTaken()
                    throw e
                }
                request.ack()
            }
        }
    }

    fun setMuted(request: LinkRequest) {
        val set = request.envelope.setMuted
        about(request, set.callId) { call ->
            val service = call.service
            // An unmute would open this phone's microphone, or a mute close it for whoever took the call back here.
            val handsOff = silence.mic || silence.takenBack
            if (isOthers(request, call)) {
                request.error(ProtoError.Code.BUSY, OTHER_DEVICE)
            } else if (service == null && !handsOff) {
                request.error(ProtoError.Code.PERMISSION_DENIED, NEEDS_SERVICE)
            } else {
                // Android has one mute: it is about the call that talks.
                val waits = !call.talks && live.values.any { it.talks }
                if (!handsOff && !waits) mutePhone(call, set.muted)
                call.muted = set.muted
                muteUplink(call.id, set.muted)
                request.ack()
            }
        }
    }

    private fun mutePhone(call: Live, muted: Boolean) {
        val service = call.service ?: return
        service.setMuted(muted)
        live.values.forEach { it.phoneMuted = false }
        call.phoneMuted = muted
    }

    /** Another call talks now: the mute is its own. Nothing is touched while this phone is silent for an iPhone. */
    private fun followMute() {
        if (silence.mic || silence.takenBack) return
        // Closing the microphone can wait: the sound may just be on its way to the other call.
        if (live.values.any { it.phoneMuted }) settleMute() else if (live.values.any { it.muted }) later(SETTLE_MS) { if (!silence.mic && !silence.takenBack) settleMute() }
    }

    /** The user goes on here, or on the iPhone. The call itself is not touched. */
    fun move(request: LinkRequest) {
        val move = request.envelope.moveCall
        about(request, move.callId) { call ->
            when {
                move.target != MoveCall.Target.PHONE && move.target != MoveCall.Target.REMOTE -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, "target")
                call.state == State.RINGING -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, "ringing")
                move.target == MoveCall.Target.REMOTE && emergency() -> refuse(request, ProtoError.Code.INVALID_ARGUMENT, EMERGENCY)
                // Only the device that has it gives it to the phone; any device may take it (several.md).
                move.target == MoveCall.Target.PHONE && isOthers(request, call) -> refuse(request, ProtoError.Code.BUSY, OTHER_DEVICE)
                else -> {
                    if (move.target == MoveCall.Target.PHONE) {
                        continueHere(call)
                    } else {
                        onTaking(peerOf(request), call.id, "")
                        val wasOnPhone = call.onPhone
                        val wasOwner = owners[call.id] == peerOf(request)
                        call.onPhone = false
                        claim(call, peerOf(request))
                        if (wasOnPhone && wasOwner) changed(call)
                    }
                    request.ack()
                }
            }
        }
    }

    /** The user wants it on this phone, and says so on this phone. */
    fun continueHere(callId: String) {
        live[callId]?.takeIf { it.state != State.RINGING }?.let(::continueHere)
    }

    private fun continueHere(call: Live) {
        if (call.onPhone) return
        call.onPhone = true
        if (owners.remove(call.id) != null) onOwner(call.id, null)
        takeOver(call)
        changed(call) // ends its sound on the iPhone, and with that the silence of this phone
    }

    /** Whoever talks here now must be heard. */
    private fun takeOver(call: Live) {
        call.muted = false
        muteUplink(call.id, false)
        // While our microphone is held silent, that ends first, and settleMute ends the mute after it.
        if (call.phoneMuted && !silence.mic) runCatching { mutePhone(call, false) }
        runCatching { call.service?.toEar() }
    }

    /** What this phone does with a call whose sound the iPhone has. Same thread. */
    fun onSilence(now: PhoneSilence) {
        val before = silence
        silence = now
        if (now.ear && !before.ear) onSpeaker()
        if (now.takenBack) {
            // The iPhone's mute of earlier must not keep him from talking here, unless it still counts.
            if (!before.takenBack) live.values.filter { it.phoneMuted && !it.muted }.forEach { mutePhone(it, false) }
        } else if (before.mic && !now.mic) {
            // Not at once: the sound may just be changing its way, and our change would look like the user's.
            later(SETTLE_MS) { if (!silence.mic && !silence.takenBack) settleMute() }
        }
    }

    /**
     * The call is, or may be, on this phone's loudspeaker. While this phone is silent it has no business there, and a mute
     * alone does not hold there on every phone (the test phone sends the volume to its hardware again).
     */
    fun onSpeaker() {
        if (silence.ear) live.values.firstNotNullOfOrNull { it.service }?.let { runCatching { it.toEar() } }
    }

    /** This phone's microphone is in the call again, so the iPhone's mute is about it again. */
    private fun settleMute() {
        val talking = live.values.singleOrNull { it.talks } ?: live.values.singleOrNull() ?: return
        if (talking.muted != live.values.any { it.phoneMuted } || talking.muted != talking.phoneMuted) runCatching { mutePhone(talking, talking.muted) }
    }

    fun sendDtmf(request: LinkRequest) {
        val dtmf = request.envelope.sendDtmf
        if (!TONES.matches(dtmf.digits)) {
            refuse(request, ProtoError.Code.INVALID_ARGUMENT, "digits")
            return
        }
        about(request, dtmf.callId) { call ->
            val service = call.service
            val now = clock.nowMs()
            val start = maxOf(now, tonesUntilMs)
            val end = start + dtmf.digits.length * (TONE_MS + GAP_MS)
            when {
                isOthers(request, call) -> request.error(ProtoError.Code.BUSY, OTHER_DEVICE)
                call.state != State.ACTIVE -> request.error(ProtoError.Code.INVALID_ARGUMENT, "not active")
                service == null -> request.error(ProtoError.Code.PERMISSION_DENIED, NEEDS_SERVICE)
                end - now > MAX_TONES * (TONE_MS + GAP_MS) -> request.error(ProtoError.Code.BUSY, "too many tones")
                else -> {
                    tonesUntilMs = end
                    dtmf.digits.forEachIndexed { i, digit ->
                        val at = start - now + i * (TONE_MS + GAP_MS)
                        later(at) { if (call.service === service && call.state == State.ACTIVE) service.startTone(digit) }
                        later(at + TONE_MS) { service.stopTone() }
                    }
                    request.ack()
                }
            }
        }
    }

    private fun about(request: LinkRequest, callId: String, action: (Live) -> Unit) = guarded(request) {
        val call = live[callId]
        if (call == null) request.error(ProtoError.Code.NOT_FOUND, "call_id") else action(call)
    }

    private fun guarded(request: LinkRequest, action: () -> Unit) {
        try {
            action()
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
        }
    }

    companion object {
        /** The iPhone ends its call when nothing followed the Ack in this time (`calls.md`). */
        const val CLAIM_MS = 10_000L
        const val REMEMBER_MS = 600_000L
        const val REPEAT_MS = 2_000L
        const val SETTLE_MS = 2_000L
        const val TONE_MS = 150L
        const val GAP_MS = 100L
        private const val MAX_PLACED = 100
        private const val MAX_TONES = 64
        private const val NEEDS_SERVICE = "needs call control"
        private const val CHANGING = "the call is changing"
        private const val EMERGENCY = "emergency number"
        private const val NOT_RINGING = "not ringing"
        private const val ANOTHER_CALL = "another call"
        private const val OTHER_DEVICE = "another device has it"
        private val CLIENT_ID = Regex("[A-Za-z0-9-]{1,64}")
        private val TONES = Regex("[0-9*#A-D]{1,32}")
    }
}
