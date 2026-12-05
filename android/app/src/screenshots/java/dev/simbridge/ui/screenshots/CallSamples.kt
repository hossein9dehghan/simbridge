package dev.simbridge.ui.screenshots

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.audio.SoundWay
import dev.simbridge.remote.audio.WayLevel
import dev.simbridge.remote.audio.WayReason
import dev.simbridge.remote.call.CallLine
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.remote.call.SoundOutput
import dev.simbridge.remote.call.SoundOutputs
import dev.simbridge.remote.sync.SoundProblem
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.remote.CallActions
import dev.simbridge.ui.remote.CallBanner
import dev.simbridge.ui.remote.CallNeed
import dev.simbridge.ui.remote.CallScreen
import dev.simbridge.ui.remote.CallSetupSection
import dev.simbridge.ui.remote.CallUi

/** The call screen of the second phone in its states. */
internal object CallSamples {
    private const val NOW = 100_000L
    private val ear = SoundOutput("ear", SoundOutput.Kind.EARPIECE)
    private val speaker = SoundOutput("speaker", SoundOutput.Kind.SPEAKER)
    private val headset = SoundOutput("aa", SoundOutput.Kind.BLUETOOTH, "Pixel Buds")
    private val outputs = SoundOutputs(listOf(ear, speaker), ear)

    private fun call(id: String = "1", state: LiveCall.State = LiveCall.State.ACTIVE, number: String = "+98 912 555 0100", here: Boolean = true, change: LiveCall.() -> LiveCall = { this }) =
        LiveCall(id, "c$id", number, 1, isIncoming = true, state = state, isHere = here, connectedAtMs = if (state == LiveCall.State.RINGING) null else NOW - 83_000, hold = LiveCall.Hold.READY).change()

    private fun line(call: LiveCall, name: String? = "Sara Ahmadi", canHold: Boolean = true) =
        CallLine(call, name, canHold = canHold, canTake = !call.isHere, canAnswerHolding = call.state == LiveCall.State.RINGING, canText = call.state == LiveCall.State.RINGING)

    private fun talking(line: CallLine, vararg more: CallLine, change: CallsState.() -> CallsState = { this }) =
        CallsState(listOf(line) + more, line, audio = CallAudioState.Active(true), way = SoundWay(TransportKind.TCP, WayLevel.STRONG, WayReason.FIRST), over = TransportKind.TCP, outputs = outputs).change()

    private fun screen(state: CallsState, change: CallUi.() -> CallUi = { this }): @Composable () -> Unit =
        { CallScreen(CallUi(state, NOW, simOf = { "Irancell" }, texts = listOf("Can’t talk now. I’ll call you back.", "I’m on my way."), hasMessages = true).change(), object : CallActions {}) }

    private val active = line(call())
    private val ringing = line(call(state = LiveCall.State.RINGING))

    /** For the call bar above the other screens (RemoteActivity): a call here, talking or ringing. */
    const val BAR_NOW = NOW
    val barTalking get() = talking(active)
    val barRinging get() = CallsState(listOf(line(call(state = LiveCall.State.RINGING, number = "+98 21 5555 0101"), "دکتر رضا کریمی")))

    val all: Map<String, @Composable () -> Unit> = linkedMapOf(
        "call-incoming" to screen(CallsState(listOf(ringing))),
        "call-incoming-unknown" to screen(CallsState(listOf(line(call(state = LiveCall.State.RINGING, number = ""), null)))),
        "call-active" to screen(talking(active)),
        "call-active-headset" to screen(talking(active) { copy(outputs = SoundOutputs(listOf(ear, speaker, headset), headset), way = SoundWay(TransportKind.GATT, WayLevel.WEAK, WayReason.OTHER_STALLED)) }),
        "call-dialing" to screen(talking(line(call(state = LiveCall.State.DIALING) { copy(connectedAtMs = null, isIncoming = false) }, null)) { copy(audio = CallAudioState.Connecting) }),
        "call-muted-speaker" to screen(talking(line(call { copy(isMuted = true) })) { copy(outputs = SoundOutputs(listOf(ear, speaker), speaker)) }),
        "call-held" to screen(talking(line(call(state = LiveCall.State.HOLDING)))),
        "call-two" to screen(talking(line(call("2", number = "+98 21 5555 0101"), null), line(call(state = LiveCall.State.HOLDING))) { copy(canSwap = true) }),
        "call-waiting" to screen(talking(active, line(call("2", LiveCall.State.RINGING, "+98 21 5555 0101"), null))),
        "call-keypad" to screen(talking(active)) { copy(keypad = true) },
        "call-away" to screen(CallsState(listOf(line(call(here = false) { copy(isOnPhone = true) })))),
        "call-lost" to screen(talking(active) { copy(isLinkLost = true) }),
        "call-helper" to screen(talking(active) { copy(audio = CallAudioState.Unavailable(CallAudioState.Problem.REFUSED), way = null) }) { copy(helper = SoundProblem.WIRELESS_DEBUGGING_OFF) },
        "call-no-microphone" to screen(talking(active) { copy(audio = CallAudioState.Active(false), mayRecord = false) }),
        "call-other-app" to screen(talking(line(call { copy(isHeldHere = true) }))),
        "call-trouble" to screen(talking(active)) { copy(trouble = CallProblem.HOLD_NOT_AVAILABLE) },
        "call-texts" to screen(CallsState(listOf(ringing))) { copy(choosesText = true) },
        "call-reason" to screen(talking(active)) { copy(asksMicrophone = true) },
        "call-banner" to {
            Page("Messages", null) {
                Column {
                    CallBanner(talking(active), NOW) {}
                    CallSetupSection(listOf(CallNeed.MICROPHONE, CallNeed.FULL_SCREEN), hasTelecom = true) {}
                }
            }
        },
    )
}
