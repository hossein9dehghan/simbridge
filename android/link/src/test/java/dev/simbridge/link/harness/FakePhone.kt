package dev.simbridge.link.harness

import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.call.CallControl
import dev.simbridge.link.call.CallInfo
import dev.simbridge.link.call.LineState
import dev.simbridge.link.call.PhoneNumbers
import dev.simbridge.link.call.ServiceCall
import dev.simbridge.protocol.v1.CallState.EndReason
import dev.simbridge.protocol.v1.CallState.State

/**
 * A phone with two SIMs and invented calls, which reports them as Android does: through the lines, and (while [full])
 * through the InCallService as well. Use from one thread.
 */
internal class FakePhone(
    private val after: (ms: Long, action: () -> Unit) -> Unit,
    private val out: (String) -> Unit,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) : CallControl {
    lateinit var center: CallCenter

    /** The user allowed MANAGE_ONGOING_CALLS. */
    var full = true

    /** The permissions for calls are there. */
    var allowed = true

    var mayPlace = true

    /** The network lets calls be put on hold. */
    var holds = true

    private inner class FakeCall(val n: Int, val incoming: Boolean, val sim: Int, val number: String, var state: State) : ServiceCall {
        var connectedAtMs = 0L

        override fun answer() {
            out("PHONE answer $n")
            after(ACT_MS) { if (state == State.RINGING) connect(this) }
        }

        override fun reject() {
            out("PHONE reject $n")
            after(ACT_MS) { finish(this, EndReason.REJECTED) }
        }

        override fun end() {
            out("PHONE end $n")
            after(ACT_MS) {
                finish(this, EndReason.LOCAL)
                resume()
            }
        }

        override fun hold() {
            out("PHONE hold $n")
            after(ACT_MS) { if (state == State.ACTIVE) hold(this, true) }
        }

        override fun unhold() {
            out("PHONE unhold $n")
            after(ACT_MS) { if (state == State.HOLDING) connect(this) }
        }

        override fun startTone(digit: Char) = out("PHONE tone $n $digit")

        override fun stopTone() = out("PHONE tone-end $n")

        override fun setMuted(muted: Boolean) = out("PHONE muted $n $muted")
        override fun toEar() = out("PHONE ear $n")
    }

    private val calls = ArrayList<FakeCall>()
    private val shown = ArrayList<FakeCall>()
    private var numbers = 0
    private var phone = LineState.IDLE
    private val lines = hashMapOf(1 to LineState.IDLE, 2 to LineState.IDLE)

    fun start() {
        for (sim in lines.keys) center.onLineState(sim, LineState.IDLE, "")
    }

    // ------------------------------------------------------------ what happens on the phone or far away

    fun ring(sim: Int = 1, number: String = "+15550100") = add(FakeCall(++numbers, true, sim, number, State.RINGING))

    /** Dialled on the phone itself. */
    fun dial(sim: Int = 1, number: String = "+15550101") = add(FakeCall(++numbers, false, sim, number, State.DIALING))

    /** The other side answers our call, or the user answers on the phone. */
    fun connect(n: Int) = with(n, ::connect)

    fun finish(n: Int, reason: EndReason) = with(n) { finish(it, reason) }

    fun hold(n: Int, on: Boolean) = with(n) { hold(it, on) }

    private fun hold(call: FakeCall, on: Boolean) {
        call.state = if (on) State.HOLDING else State.ACTIVE
        report(call)
    }

    /** As Telecom does it after a call that was ended on this phone. */
    private fun resume() {
        if (calls.none { it.state == State.ACTIVE || it.state == State.DIALING }) calls.firstOrNull { it.state == State.HOLDING }?.let { after(ACT_MS) { if (it.state == State.HOLDING) connect(it) } }
    }

    /** Takes the InCallService away in the middle of calls. */
    fun dropService() {
        full = false
        shown.clear()
        center.onServiceGone()
    }

    /** 0 = the newest. */
    private fun with(n: Int, action: (FakeCall) -> Unit) {
        val call = if (n == 0) calls.lastOrNull() else calls.firstOrNull { it.n == n }
        if (call == null) out("PHONE no such call") else action(call)
    }

    private fun add(call: FakeCall): Int {
        if (call.state == State.DIALING) calls.filter { it.state == State.ACTIVE }.forEach { it.state = State.HOLDING }
        calls += call
        out("PHONE ${call.state} ${call.n} sim=${call.sim}")
        report(call)
        return call.n
    }

    private fun connect(call: FakeCall) {
        if (call !in calls) return
        for (other in calls) if (other !== call && other.state == State.ACTIVE) {
            other.state = State.HOLDING
            report(other)
        }
        call.state = State.ACTIVE
        if (call.connectedAtMs == 0L) call.connectedAtMs = wallClockMs()
        report(call)
    }

    private fun finish(call: FakeCall, reason: EndReason) {
        if (!calls.remove(call)) return
        call.state = State.ENDED
        report(call, reason)
        if (shown.remove(call)) center.onServiceCallRemoved(call)
        if (shown.isEmpty()) center.onServiceGone()
    }

    // ------------------------------------------------------------ what Android reports

    private fun report(call: FakeCall, reason: EndReason = EndReason.END_REASON_UNSPECIFIED) {
        val line = stateOf(calls.filter { it.sim == call.sim })
        if (line != lines[call.sim]) {
            lines[call.sim] = line
            center.onLineState(call.sim, line, calls.firstOrNull { it.sim == call.sim && it.state == State.RINGING }?.number.orEmpty())
        }
        val now = stateOf(calls)
        if (now != phone) {
            phone = now
            center.onPhoneState(now)
        }
        if (!full) return
        if (call !in shown) {
            if (call.state == State.ENDED) return
            shown += call
        }
        center.onServiceCall(call, CallInfo(call.state, call.incoming, call.number, call.sim, call.connectedAtMs, reason, canHold = holds && (call.state == State.ACTIVE || call.state == State.HOLDING)))
    }

    private fun stateOf(some: List<FakeCall>) = when {
        some.any { it.state == State.RINGING } -> LineState.RINGING
        some.isNotEmpty() -> LineState.OFFHOOK
        else -> LineState.IDLE
    }

    // ------------------------------------------------------------ CallControl

    private fun check() {
        if (!allowed) throw SecurityException("fake")
    }

    override fun lines(): Map<Int, LineState> {
        check()
        return lines.toMap()
    }

    override fun answer() {
        check()
        calls.firstOrNull { it.state == State.RINGING }?.answer()
    }

    /** As Telecom does it: the call in progress is in front of a ringing one. */
    override fun end(): Boolean {
        check()
        val front = calls.firstOrNull { it.state == State.ACTIVE || it.state == State.DIALING }
            ?: calls.firstOrNull { it.state == State.RINGING } ?: calls.firstOrNull() ?: return false
        if (front.state == State.RINGING) front.reject() else front.end()
        return true
    }

    override fun resolveSubscription(subscriptionId: Int): Int? {
        check()
        return (if (subscriptionId == 0) 1 else subscriptionId).takeIf { it in lines }
    }

    override fun isEmergency(address: String) = PhoneNumbers.isEmergency(address) { it == "110" || it == "115" }

    override fun place(subscriptionId: Int, address: String) {
        check()
        if (!mayPlace) throw SecurityException("fake")
        out("PHONE place sim=$subscriptionId digits=${address.count(Char::isDigit)}")
        if (address.endsWith(NOTHING)) return
        after(ACT_MS) {
            val n = dial(subscriptionId, address)
            when {
                address.endsWith(BUSY) -> after(CONNECT_MS) { finish(n, EndReason.FAILED) }
                !address.endsWith(NO_ANSWER) -> after(CONNECT_MS) { if (calls.any { it.n == n && it.state == State.DIALING }) connect(n) }
            }
        }
    }

    companion object {
        const val ACT_MS = 100L
        const val CONNECT_MS = 600L

        /** Endings of a dialled number. */
        const val NOTHING = "99"
        const val BUSY = "98"
        const val NO_ANSWER = "97"
    }
}
