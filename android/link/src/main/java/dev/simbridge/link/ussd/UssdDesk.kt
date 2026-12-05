package dev.simbridge.link.ussd

import dev.simbridge.link.ask.RateLimit
import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.UssdRequest
import dev.simbridge.protocol.v1.UssdState
import dev.simbridge.protocol.v1.UssdState.Failure
import dev.simbridge.protocol.v1.UssdState.State
import dev.simbridge.protocol.v1.Error as ProtoError

/** The phone's way to run a service code. Methods throw [SecurityException] when a permission is missing. */
internal interface UssdPort {
    /** False: this phone has no telephony. */
    val available: Boolean

    /** 0 = the default voice SIM. Null if there is none. */
    fun resolveSubscription(subscriptionId: Int): Int?

    fun isEmergency(digits: String): Boolean

    /** [done] is called later, at most once, on the desk's thread. The carrier's text is personal: never log it. */
    fun run(subscriptionId: Int, code: String, done: (Outcome) -> Unit)

    sealed interface Outcome {
        class Answer(val text: String) : Outcome // not a data class: toString would print it
        data object Refused : Outcome
        data object NoService : Outcome
    }
}

/** Service codes for the iPhones. Everything is in memory only and for a short time. */
internal class UssdDesk(
    private val port: UssdPort,
    private val clock: LinkClock,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
) : RequestDesk {
    private class Run(val peer: String, val id: String, val atMs: Long) {
        var state: UssdState = UssdState.newBuilder().setClientId(id).setState(State.RUNNING).build()
        val askers = HashSet<ControlSession>()

        /** Android has said what became of it, or never will. */
        var over = false
    }

    private val runs = ArrayList<Run>()
    private val active = HashMap<String, ControlSession>()
    private val limit = RateLimit(clock, RUNS, RUNS_MS)
    private var calls = false

    /** The newest one. It may be forgotten by the rest, but the line is busy until Android has answered. */
    private var last: Run? = null

    override val kind = Envelope.PayloadCase.USSD_REQUEST

    override fun onRequest(request: LinkRequest) {
        if (!port.available) return run { request.error(ProtoError.Code.UNSUPPORTED) }
        val ask = request.envelope.ussdRequest
        val peer = peerTag(request.session.peerStaticKey)
        runs.removeAll { clock.nowMs() - it.atMs >= REMEMBER_MS }
        val known = runs.firstOrNull { it.peer == peer && it.id == ask.clientId }
        when {
            !CLIENT_ID.matches(ask.clientId) -> request.error(ProtoError.Code.INVALID_ARGUMENT, "client_id")
            ask.action != UssdRequest.Action.RUN && ask.action != UssdRequest.Action.GET -> request.error(ProtoError.Code.INVALID_ARGUMENT, "action")
            known != null -> answer(request, known) // also RUN: never twice
            ask.action == UssdRequest.Action.GET -> request.error(ProtoError.Code.NOT_FOUND, "client_id")
            else -> try {
                start(request, ask, peer)
            } catch (_: SecurityException) {
                request.error(ProtoError.Code.PERMISSION_DENIED)
            }
        }
    }

    private fun answer(request: LinkRequest, run: Run) {
        request.reply(Envelope.newBuilder().setUssdState(run.state))
        if (request.session.isOpen) run.askers += request.session
    }

    private fun start(request: LinkRequest, ask: UssdRequest, peer: String) {
        when (UssdCodes.kind(ask.code, port::isEmergency)) {
            UssdCodes.Kind.REFUSED -> return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "code") }
            UssdCodes.Kind.CHANGES_SERVICE -> if (!ask.changesService) {
                val state = UssdState.newBuilder().setClientId(ask.clientId).setState(State.FAILED).setFailure(Failure.CHANGES_SERVICE)
                return run { request.reply(Envelope.newBuilder().setUssdState(state)) }
            }
            UssdCodes.Kind.PLAIN -> Unit
        }
        if (ask.subscriptionId < 0) return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "subscription_id") }
        if (calls || inTheWay()) return run { request.error(ProtoError.Code.BUSY) }
        val subscription = port.resolveSubscription(ask.subscriptionId) ?: return run { request.error(ProtoError.Code.NOT_FOUND, "subscription_id") }
        if (!limit.take(peer)) return run { request.error(ProtoError.Code.BUSY) }

        // Before the code: whatever happens now, a repeat must not run it again.
        val run = Run(peer, ask.clientId, clock.nowMs())
        runs += run
        last = run
        while (runs.size > MOST) runs.removeAt(0)
        try {
            port.run(subscription, ask.code) { done(run, it) }
        } catch (e: SecurityException) {
            run.over = true
            runs.remove(run) // Android did not take it
            throw e
        } catch (_: RuntimeException) {
            done(run, UssdPort.Outcome.Refused)
        }
        wait(run)
        answer(request, run)
    }

    private fun inTheWay() = last?.let { !it.over && clock.nowMs() - it.atMs < BLOCKED_MS } == true

    /** In steps that the hub's executor keeps the CPU awake for. */
    private fun wait(run: Run) {
        later(STEP_MS) {
            when {
                run.state.state != State.RUNNING -> Unit
                clock.nowMs() - run.atMs >= TIMEOUT_MS -> finish(run) { setState(State.FAILED).setFailure(Failure.TIMEOUT) }
                else -> wait(run)
            }
        }
    }

    private fun done(run: Run, outcome: UssdPort.Outcome) {
        run.over = true
        if (run.state.state != State.RUNNING) return // too late
        finish(run) {
            when (outcome) {
                is UssdPort.Outcome.Answer -> setState(State.ANSWERED).setText(clip(outcome.text))
                UssdPort.Outcome.Refused -> setState(State.FAILED).setFailure(Failure.REFUSED)
                UssdPort.Outcome.NoService -> setState(State.FAILED).setFailure(Failure.NO_SERVICE)
            }
        }
    }

    private fun finish(run: Run, edit: UssdState.Builder.() -> UssdState.Builder) {
        run.state = run.state.toBuilder().edit().build()
        val session = active[run.peer] ?: return
        if (session in run.askers) session.send(Envelope.newBuilder().setUssdState(run.state)) // needs no Ack
    }

    /** Never half a character. */
    private fun clip(text: String): String =
        if (text.length <= TEXT) text else text.take(if (Character.isHighSurrogate(text[TEXT - 1])) TEXT - 1 else TEXT)

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    override fun onClosed(session: ControlSession) {
        active.values.remove(session)
        runs.forEach { it.askers -= session }
    }

    override fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        runs.filter { it.peer == peer }.forEach { it.askers.clear() }
        runs.removeAll { it.peer == peer }
    }

    override fun onCalls(live: Boolean) {
        calls = live
    }

    companion object {
        const val TIMEOUT_MS = 60_000L
        const val BLOCKED_MS = 120_000L
        const val REMEMBER_MS = 600_000L
        const val STEP_MS = 10_000L
        const val TEXT = 2_000
        private const val MOST = 20
        private const val RUNS = 10
        private const val RUNS_MS = 600_000L
        private val CLIENT_ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
