package dev.simbridge.remote.sync

import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.RingDevice
import dev.simbridge.protocol.v1.RingState
import dev.simbridge.protocol.v1.UssdRequest
import dev.simbridge.protocol.v1.UssdState
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.call.EmergencyNumbers
import dev.simbridge.remote.link.LinkFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

// What is asked of the SIM phone itself (device.md), as the iPhone's PhoneRequests. States come as answers and, after a question on a session, by themselves.
// Nothing is stored, nothing is logged, and nothing that rings or costs money is sent without the user's touch or repeated after a lost session.

/** Makes the SIM phone heard. On [scope]'s single thread. */
class PhoneRinger(private val scope: CoroutineScope, private val link: PhoneLink, private val now: () -> Long = System::currentTimeMillis) {
    enum class Ended { HERE, ON_PHONE, TIME_UP, CALL, FAILED }

    data class State(
        val ringing: Boolean = false,
        /** Wall clock: when it stops by itself. */
        val endsAtMs: Long? = null,
        val ended: Ended? = null,
        val mayBeSilent: Boolean = false,
        val problem: RequestProblem? = null,
        val asking: Boolean = false,
    )

    private val states = MutableStateFlow(State())
    val state: StateFlow<State> get() = states
    var patience: suspend () -> Unit = {}
    private var open = false
    private var session = 0L

    fun opened() {
        open = true
        scope.launch { ask(RingDevice.Action.GET) }
    }

    fun closed() {
        open = false
    }

    suspend fun start() = ask(RingDevice.Action.START)
    suspend fun stop() = ask(RingDevice.Action.STOP)

    fun connected() {
        if (open || states.value.ringing) scope.launch { ask(RingDevice.Action.GET) }
    }

    fun receive(message: RingState, session: Long) {
        if (session < this.session) return
        this.session = session
        apply(message)
    }

    fun reset() {
        states.value = State()
    }

    private suspend fun ask(action: RingDevice.Action) = scope.here {
        val touch = action != RingDevice.Action.GET
        if (touch) states.value = states.value.copy(asking = true)
        patience()
        try {
            val reply = link.request(Envelope.newBuilder().setRingDevice(RingDevice.newBuilder().setAction(action)))
            states.value = states.value.copy(problem = if (reply.hasRingState()) null else RequestProblem.NEEDS_UPDATE)
            if (reply.hasRingState()) apply(reply.ringState)
        } catch (e: LinkFailure) {
            states.value = states.value.copy(problem = RequestProblem.of(e))
        } finally {
            if (touch) states.value = states.value.copy(asking = false)
        }
    }

    private fun apply(m: RingState) {
        val ended = if (m.ringing) null else when (m.ended) {
            RingState.Ended.BY_REMOTE -> Ended.HERE
            RingState.Ended.ON_PHONE -> Ended.ON_PHONE
            RingState.Ended.TIME_UP -> Ended.TIME_UP
            RingState.Ended.CALL -> Ended.CALL
            RingState.Ended.FAILED -> Ended.FAILED
            else -> null
        }
        states.value = states.value.copy(ringing = m.ringing, endsAtMs = if (m.ringing && m.endsInS > 0) now() + m.endsInS * 1000L else null, ended = ended, mayBeSilent = m.mayBeSilent)
    }
}

/** A service code of the carrier, such as *141#. Pure. */
object ServiceCode {
    /** What a code changes at the carrier, for the question before it. */
    enum class Change { FORWARDING, BARRING, WAITING, CALLER_ID, OTHER }

    sealed interface Kind {
        data object Ask : Kind

        /** It changes a service of the SIM. */
        data class Changes(val change: Change) : Kind

        /** Never run from here: PINs, emergency, what some phones erase themselves with. */
        data object Refused : Kind
    }

    const val LONGEST = 100
    private val SHAPE = Regex("(\\*#|\\*\\*|##|\\*|#)\\d+(\\*\\d*)*#")

    /** Without spaces, dashes and brackets, in ASCII digits. */
    fun cleaned(text: String): String = ContactMatch.asciiDigits(text).filter { it in '0'..'9' || it == '*' || it == '#' }

    /** Null: not a service code. */
    fun kind(text: String): Kind? {
        val code = cleaned(text)
        if (code.length > LONGEST || !SHAPE.matches(code)) return null
        val digits = code.dropWhile { it == '*' || it == '#' }.takeWhile { it in '0'..'9' }
        // Those that are one everywhere; a country's own number can be a carrier's code elsewhere, and the phone checks again.
        if (EmergencyNumbers.contains(code.filter { it in '0'..'9' }, region = "")) return Kind.Refused
        val asking = code.startsWith("*#")
        if (code == "*#06#" || code.startsWith("*2767*") || code.startsWith("*#2767")) return Kind.Refused
        if (!asking && digits in listOf("03", "04", "042", "05", "052")) return Kind.Refused
        if (asking) return Kind.Ask
        return when (digits) {
            "002", "004", "21", "61", "62", "67" -> Kind.Changes(Change.FORWARDING)
            "33", "330", "331", "332", "333", "35", "351", "353" -> Kind.Changes(Change.BARRING)
            "43" -> Kind.Changes(Change.WAITING)
            "30", "31", "76", "77", "300" -> Kind.Changes(Change.CALLER_ID)
            "37", "66", "75" -> Kind.Changes(Change.OTHER)
            else -> Kind.Ask
        }
    }
}

/** Runs a service code once, and tells what the carrier says. On [scope]'s single thread. */
class ServiceCodeRunner(private val scope: CoroutineScope, private val link: PhoneLink, private val timing: Timing = Timing()) {
    class Timing(
        /** The phone gives up after 60 s. */
        val answerMs: Long = 75_000,
    )

    sealed interface Phase {
        data object Sending : Phase
        data object Running : Phase
        data class Answered(val text: String) : Phase
        data object Refused : Phase
        data object NoService : Phase
        data object Timeout : Phase

        /** The phone wants to be told that it changes a service. */
        data object ChangesService : Phase
        data class Failed(val problem: RequestProblem) : Phase

        /** Nobody knows any more; it may have been run. */
        data object Unknown : Phase
    }

    data class Run(val id: String, val code: String, val subscription: Int, val phase: Phase = Phase.Sending) {
        val isOver get() = phase != Phase.Sending && phase != Phase.Running
    }

    private val runs = MutableStateFlow<Run?>(null)

    /** The one on the screen. The answer stays in memory only while it is looked at. */
    val run: StateFlow<Run?> get() = runs
    private var watch: Job? = null

    /** After the user has said yes to this very code. */
    suspend fun start(code: String, subscription: Int, changesService: Boolean) = scope.here {
        if (runs.value?.isOver == false) return@here
        val new = Run(UUID.randomUUID().toString(), ServiceCode.cleaned(code), subscription)
        runs.value = new
        val request = UssdRequest.newBuilder().setAction(UssdRequest.Action.RUN).setClientId(new.id).setCode(new.code).setSubscriptionId(subscription).setChangesService(changesService)
        send(request, new.id)
        waitForAnswer(new.id)
    }

    /** The answer is gone from here. */
    fun dismiss() {
        watch?.cancel()
        runs.value = null
    }

    /** A RUN whose answer got lost is asked about, never sent again. */
    fun connected() {
        val run = runs.value ?: return
        if (!run.isOver) scope.launch { look(run.id) }
    }

    fun receive(message: UssdState) = apply(message)

    fun reset() = dismiss()

    private suspend fun look(id: String) = send(UssdRequest.newBuilder().setAction(UssdRequest.Action.GET).setClientId(id), id)

    private suspend fun send(request: UssdRequest.Builder, id: String) {
        val isRun = request.action == UssdRequest.Action.RUN
        try {
            val reply = link.request(Envelope.newBuilder().setUssdRequest(request))
            if (!reply.hasUssdState()) return set(Phase.Failed(RequestProblem.NEEDS_UPDATE), id)
            apply(reply.ussdState)
        } catch (e: LinkFailure) {
            when (val problem = RequestProblem.of(e)) {
                // It was not handed over: nothing ran.
                RequestProblem.NOT_CONNECTED -> if (isRun) set(Phase.Failed(problem), id)
                // It may be running. The next session asks.
                RequestProblem.NO_ANSWER -> Unit
                RequestProblem.NOT_FOUND -> set(if (isRun) Phase.Failed(problem) else Phase.Unknown, id)
                else -> set(Phase.Failed(problem), id)
            }
        }
    }

    private fun waitForAnswer(id: String) {
        watch?.cancel()
        watch = scope.launch {
            delay(timing.answerMs)
            look(id)
            if (runs.value?.let { it.id == id && !it.isOver } == true) set(Phase.Unknown, id)
        }
    }

    private fun apply(m: UssdState) {
        when (m.state) {
            UssdState.State.RUNNING -> set(Phase.Running, m.clientId)
            UssdState.State.ANSWERED -> set(Phase.Answered(m.text.take(2000)), m.clientId)
            UssdState.State.FAILED -> set(
                when (m.failure) {
                    UssdState.Failure.NO_SERVICE -> Phase.NoService
                    UssdState.Failure.TIMEOUT -> Phase.Timeout
                    UssdState.Failure.CHANGES_SERVICE -> Phase.ChangesService
                    else -> Phase.Refused
                },
                m.clientId,
            )
            else -> Unit
        }
    }

    private fun set(phase: Phase, id: String) {
        val current = runs.value ?: return
        if (current.id != id || current.isOver) return
        runs.value = current.copy(phase = phase)
        if (runs.value?.isOver == true && phase != Phase.Unknown) watch?.cancel()
    }
}
