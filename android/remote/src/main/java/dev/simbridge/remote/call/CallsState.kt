package dev.simbridge.remote.call

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.audio.SoundWay

/** One call for the screens, with what can be done with it now. */
data class CallLine(
    val call: LiveCall,
    /** From the SIM phone's contacts. */
    val name: String? = null,
    val canHold: Boolean = false,
    val canTake: Boolean = false,
    /** It rings, and the other one can be put on hold for it. */
    val canAnswerHolding: Boolean = false,
    /** It can be rejected with a text. */
    val canText: Boolean = false,
) {
    val id: String get() = call.id

    // `toString` would print the name.
    override fun toString(): String = "CallLine($call)"
}

/** What the screens show of the calls. Immutable. */
data class CallsState(
    /** Every live call of the SIM phone, also those that are not here. */
    val lines: List<CallLine> = emptyList(),
    /** The one that talks on this phone, or is dialled here. */
    val talking: CallLine? = null,
    val canSwap: Boolean = false,
    /** The connection broke in a call. */
    val isLinkLost: Boolean = false,
    val audio: CallAudioState = CallAudioState.None,
    /** Where the sound goes, how good that is and why; null: an older SIM phone, or no sound. */
    val way: SoundWay? = null,
    /** Where messages go; null: no connection. */
    val over: TransportKind? = null,
    val outputs: SoundOutputs = SoundOutputs(),
    val mayRecord: Boolean = true,
) {
    /** On hold beside [talking]. */
    val held: CallLine? get() = lines.firstOrNull { it.call.isCarried && it.id != talking?.id && it.call.state == LiveCall.State.HOLDING }

    /** Rings here. */
    val ringing: CallLine? get() = lines.firstOrNull { it.call.isHere && it.call.state == LiveCall.State.RINGING }

    /** Goes on, on the SIM phone. */
    val away: CallLine? get() = lines.firstOrNull { !it.call.isHere && it.call.state != LiveCall.State.RINGING && !it.call.isEnding }

    /** What the call screen is about: the call here, one that rings here, or one that could be taken. */
    val front: CallLine? get() = talking ?: ringing ?: away

    /** A call is carried here, or one rings: the line "back to the call". */
    val isHere: Boolean get() = talking != null || ringing != null

    companion object {
        fun of(calls: RemoteCalls, way: SoundWay?, over: TransportKind?, outputs: SoundOutputs, nameOf: (String) -> String?): CallsState {
            val lines = calls.calls.map { call ->
                CallLine(call, if (call.number.isEmpty()) null else nameOf(call.number), calls.canHold(call), calls.canTake(call), calls.canAnswerHolding(call), calls.canRejectWithText(call))
            }
            return CallsState(
                lines, calls.talking?.let { talking -> lines.first { it.id == talking.id } }, calls.canSwap, calls.isLinkLost, calls.audio.state, way, over, outputs, calls.audio.mayRecord,
            )
        }
    }
}
