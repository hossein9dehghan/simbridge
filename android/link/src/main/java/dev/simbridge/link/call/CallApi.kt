package dev.simbridge.link.call

import dev.simbridge.protocol.v1.CallState

/** What telephony says about one SIM, or Telecom about the whole phone. Ringing wins over a call in progress. */
internal enum class LineState { IDLE, RINGING, OFFHOOK }

/**
 * Call control with Android's public APIs. It cannot name a call: "the ringing call" and "the foreground call" are all
 * there is. Methods throw [SecurityException] when a permission is missing.
 */
internal interface CallControl {
    /** Every active SIM, right now. */
    fun lines(): Map<Int, LineState>

    /** Answers the ringing call. Android does not say whether it worked. */
    fun answer()

    /** Ends or rejects the foreground call, whichever it is. False if Android did not. */
    fun end(): Boolean

    /** The SIM to call with, 0 = the default voice SIM. Null if there is none, or it cannot make calls. */
    fun resolveSubscription(subscriptionId: Int): Int?

    /** True also when it cannot be ruled out. */
    fun isEmergency(address: String): Boolean

    fun place(subscriptionId: Int, address: String)
}

/** One call of the InCallService: every action is about exactly this call. Compared by identity. */
internal interface ServiceCall {
    fun answer()
    fun reject()
    fun end()
    fun hold()

    /** Android puts the call that talks on hold for it. */
    fun unhold()
    fun startTone(digit: Char)
    fun stopTone()

    /** Android has one mute for all calls. */
    fun setMuted(muted: Boolean)

    /** Off the loudspeaker, if it is on it: somebody takes this phone to the ear. Also phone-wide. */
    fun toEar()
}

/**
 * What the InCallService knows of a call. [state] null: nothing that the iPhone has a state for (for example while
 * Android screens the call). Not a data class: `toString` would print the number.
 */
internal class CallInfo(
    val state: CallState.State?,
    val incoming: Boolean,
    /** Empty when withheld. */
    val address: String,
    /** 0 = unknown. */
    val subscriptionId: Int,
    val connectedAtMs: Long = 0,
    val endReason: CallState.EndReason = CallState.EndReason.END_REASON_UNSPECIFIED,
    /** The network or Android says that it is an emergency call, or a call back after one. */
    val emergency: Boolean = false,
    /** Android can put it on hold as it is now. */
    val canHold: Boolean = false,
)
