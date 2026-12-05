package dev.simbridge.link.device

import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.SimList

/** The inserted SIMs. Returns an empty list without permission. */
interface SimSource {
    fun current(): SimList
}

/** Battery, signal and call-audio state. */
interface DeviceStatusSource {
    fun current(): DeviceStatus
}

/** Whether call audio can be bridged right now; implemented by the app once the shell server is wired in. */
fun interface CallAudioState {
    /** Null when ready, otherwise one of the fixed words in the proto. */
    fun unavailableReason(): String?
}
