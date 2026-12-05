package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlRequest
import dev.simbridge.protocol.v1.ControlState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Settings of the SIM phone, changed from here (controls.md), as the iPhone's PhoneControls. What was asked for is shown until the phone says what became of it; then it
 * is what the phone read. Nothing is stored or logged, nothing is sent without the user, and nothing is repeated after a lost session. On [scope]'s single thread.
 */
class PhoneControls(private val scope: CoroutineScope, private val link: PhoneLink, private val timing: Timing = Timing()) {
    class Timing(
        /** No word for so long: what was read counts again. */
        val wordMs: Long = 40_000,
        /** While the phone would take a change back: it wants to hear from here. */
        val proofMs: Long = 6_000,
    )

    enum class Control(val message: ControlItem.Control) {
        AIRPLANE_MODE(ControlItem.Control.AIRPLANE_MODE), REFRESH_NETWORK(ControlItem.Control.REFRESH_NETWORK), MOBILE_DATA(ControlItem.Control.MOBILE_DATA),
        DATA_SIM(ControlItem.Control.DATA_SIM), DATA_ROAMING(ControlItem.Control.DATA_ROAMING), WIFI(ControlItem.Control.WIFI), DO_NOT_DISTURB(ControlItem.Control.DO_NOT_DISTURB),
        SOUND_MODE(ControlItem.Control.SOUND_MODE), RING_VOLUME(ControlItem.Control.RING_VOLUME), FLASHLIGHT(ControlItem.Control.FLASHLIGHT),
        BATTERY_SAVER(ControlItem.Control.BATTERY_SAVER), LOCATION(ControlItem.Control.LOCATION), SCREEN(ControlItem.Control.SCREEN), MEDIA(ControlItem.Control.MEDIA),
        RESTART(ControlItem.Control.RESTART),

        /** By the slot of the SIM. */
        NETWORK_MODE_1(ControlItem.Control.NETWORK_MODE_1), NETWORK_MODE_2(ControlItem.Control.NETWORK_MODE_2);

        companion object {
            /** Null: one that this version does not know. */
            fun of(control: ControlItem.Control): Control? = entries.firstOrNull { it.message == control }
            fun networkMode(slot: Int): Control = if (slot == 1) NETWORK_MODE_1 else NETWORK_MODE_2
        }
    }

    enum class Reason {
        NEEDS_HELPER, NOT_ON_THIS_PHONE, IN_A_CALL, NOT_ALLOWED, NEEDS_BLUETOOTH, NEEDS_USB_DEBUGGING, CHARGING, FAILED, UNDONE, NO_SERVICE,

        /** Of a later version. */
        OTHER;

        companion object {
            fun of(reason: ControlItem.Reason): Reason? = when (reason) {
                ControlItem.Reason.REASON_UNSPECIFIED -> null
                ControlItem.Reason.NEEDS_HELPER -> NEEDS_HELPER
                ControlItem.Reason.NOT_ON_THIS_PHONE -> NOT_ON_THIS_PHONE
                ControlItem.Reason.IN_A_CALL -> IN_A_CALL
                ControlItem.Reason.NOT_ALLOWED -> NOT_ALLOWED
                ControlItem.Reason.NEEDS_BLUETOOTH -> NEEDS_BLUETOOTH
                ControlItem.Reason.NEEDS_USB_DEBUGGING -> NEEDS_USB_DEBUGGING
                ControlItem.Reason.CHARGING -> CHARGING
                ControlItem.Reason.FAILED -> FAILED
                ControlItem.Reason.UNDONE -> UNDONE
                ControlItem.Reason.NO_SERVICE -> NO_SERVICE
                else -> OTHER
            }
        }
    }

    data class Item(
        /** Why it cannot be changed now. */
        val reason: Reason? = null,
        /** As the phone read it; null: it does not know. */
        val value: Int? = null,
        val most: Int = 0,
        val working: Boolean = false,
        val failed: Reason? = null,
        /** The phone takes it back in so many seconds, unless it hears from here. */
        val undoInS: Int? = null,
        /** Of a network mode, the newest first. */
        val options: List<Int> = emptyList(),
    ) {
        companion object {
            fun of(item: ControlItem) = Item(
                Reason.of(item.reason), if (item.known) item.value else null, item.most, item.working, Reason.of(item.failed), item.undoInS.takeIf { it > 0 },
                item.optionsList.take(10),
            )
        }
    }

    enum class Access { UNKNOWN, ALLOWED, SWITCHED_OFF }

    /** Of the last wish: a reason of the phone, or what went wrong with asking. */
    data class Problem(val reason: Reason? = null, val request: RequestProblem? = null)

    data class State(
        val access: Access = Access.UNKNOWN,
        val items: Map<Control, Item> = emptyMap(),
        /** What was asked for and is under way, by control. */
        val wishes: Map<Control, Int> = emptyMap(),
        val problems: Map<Control, Problem> = emptyMap(),
        /** Of the last question. */
        val problem: RequestProblem? = null,
    ) {
        val needsUpdate get() = problem == RequestProblem.NEEDS_UPDATE

        /** What was asked for, or what the phone read. */
        fun value(control: Control): Int? = wishes[control] ?: items[control]?.value
        fun isOn(control: Control) = value(control) == 1
        fun isBusy(control: Control) = control in wishes || items[control]?.working == true

        /** Null: it can be changed. */
        fun obstacle(control: Control): Reason? = items[control].let { if (it == null) Reason.NOT_ON_THIS_PHONE else it.reason }

        /** The phone has it. */
        fun has(control: Control) = items[control]?.let { it.reason != Reason.NOT_ON_THIS_PHONE } ?: false

        /** Something would be taken back without a word from here: the soonest, in seconds. */
        val undoInS: Int? get() = items.values.mapNotNull { it.undoInS }.minOrNull()
    }

    private class Wish(val round: Int, val value: Int, var begun: Boolean = false)

    private val states = MutableStateFlow(State())
    val state: StateFlow<State> get() = states

    /** Waits out a moment without a link. */
    var patience: suspend () -> Unit = {}
    private var session = 0L
    private var rounds = 0
    private val wishes = HashMap<Control, Wish>()
    private var proof: Job? = null

    /** On every new active session: a wish of before may have been lost with its session. It is asked about, not repeated. */
    fun connected() {
        // It is back from its restart.
        wishes.remove(Control.RESTART)
        publish()
        scope.launch { ask() }
    }

    suspend fun ask() = scope.here {
        patience()
        try {
            val reply = link.request(Envelope.newBuilder().setControlRequest(ControlRequest.newBuilder().setAction(ControlRequest.Action.GET)))
            if (!reply.hasControlState()) return@here update { copy(problem = RequestProblem.NEEDS_UPDATE) }
            update { copy(problem = null) }
            apply(reply.controlState)
        } catch (e: LinkFailure) {
            update { copy(problem = RequestProblem.of(e)) }
        }
    }

    /** The user's touch, never anything else. */
    suspend fun set(control: Control, value: Int) = scope.here {
        val round = ++rounds
        wishes[control] = Wish(round, value)
        update { copy(problems = problems - control) }
        publish()
        val request = ControlRequest.newBuilder().setAction(ControlRequest.Action.SET).setControl(control.message).setValue(value)
        if (control == Control.RESTART) request.clientId = UUID.randomUUID().toString()
        patience()
        try {
            val reply = link.request(Envelope.newBuilder().setControlRequest(request))
            if (!reply.hasControlState()) {
                update { copy(problem = RequestProblem.NEEDS_UPDATE) }
                return@here end(control, round, Problem(request = RequestProblem.NEEDS_UPDATE))
            }
            val message = reply.controlState
            apply(message)
            val refused = Reason.of(message.refused)
            val item = states.value.items[control]
            when {
                refused != null -> end(control, round, Problem(refused))
                message.allowed && item?.working == true -> begun(control, round)
                else -> end(control, round, item?.failed?.let { Problem(it) })
            }
        } catch (e: LinkFailure) {
            val why = RequestProblem.of(e)
            if (why == RequestProblem.NEEDS_UPDATE) update { copy(problem = why) }
            // A phone that restarts may not answer any more.
            if (control == Control.RESTART && why == RequestProblem.NO_ANSWER) return@here begun(control, round)
            end(control, round, Problem(request = why))
        }
    }

    fun receive(message: ControlState, session: Long) {
        if (session < this.session) return
        this.session = session
        apply(message)
    }

    fun reset() {
        proof?.cancel()
        proof = null
        wishes.clear()
        states.value = State()
    }

    private fun apply(message: ControlState) {
        val items = message.itemsList.take(50).mapNotNull { item -> Control.of(item.control)?.let { it to Item.of(item) } }.toMap()
        update { copy(access = if (message.allowed) Access.ALLOWED else Access.SWITCHED_OFF, items = items, problem = if (needsUpdate) null else problem) }
        for ((control, wish) in wishes.toList()) if (wish.begun && items[control]?.working != true) end(control, wish.round, items[control]?.failed?.let { Problem(it) })
        for ((control, item) in items) if (control !in wishes && (item.failed == Reason.UNDONE || item.failed == Reason.NO_SERVICE)) update { copy(problems = problems + (control to Problem(item.failed))) }
        publish()
        prove()
    }

    private fun begun(control: Control, round: Int) {
        val wish = wishes[control]?.takeIf { it.round == round } ?: return
        wish.begun = true
        scope.launch {
            delay(timing.wordMs)
            if (wishes[control]?.round != round) return@launch
            end(control, round, if (control == Control.RESTART) null else Problem(request = RequestProblem.NO_ANSWER))
            ask()
        }
    }

    private fun end(control: Control, round: Int, why: Problem?) {
        if (wishes[control]?.round != round) return
        wishes.remove(control)
        update { copy(problems = if (why == null) problems - control else problems + (control to why)) }
        publish()
    }

    /** The phone takes the change back if it does not hear from here after it. */
    private fun prove() {
        if (proof != null || states.value.items.values.none { it.undoInS != null }) return
        proof = scope.launch {
            delay(timing.proofMs)
            ask()
            proof = null
            // Not heard there, or too early: once more. Without a link the next session asks.
            if (states.value.problem == null) prove()
        }
    }

    private fun publish() = update { copy(wishes = this@PhoneControls.wishes.mapValues { it.value.value }) }

    private inline fun update(change: State.() -> State) {
        states.value = states.value.change()
    }
}
