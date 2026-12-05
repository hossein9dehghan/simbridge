package dev.simbridge.link.controls

import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlItem.Control

/**
 * The settings of this phone that an iPhone may change; implemented by the app. Methods return at once and may be called from any thread.
 * The app calls `SimBridgeLink.onControlsChanged` when [allowed] or [items] may answer differently.
 */
interface ControlsPort {
    /** The user of this phone wants it. */
    val allowed: Boolean

    /** Every control, as Android says it now. */
    fun items(): List<ControlItem>

    /** Nothing is touched before this call has returned; [items] says `working` at once. */
    fun set(control: Control, value: Int)

    /** An iPhone has just asked, so the link works also after what was changed last. */
    fun seen()

    /** An iPhone wants to hear of changes. */
    fun watch(watching: Boolean)

    companion object {
        /** By the slot of the SIM. */
        val NETWORK_MODES = listOf(Control.NETWORK_MODE_1, Control.NETWORK_MODE_2)

        /** Not while a call rings, is dialled or goes on. */
        val NOT_IN_CALLS = setOf(
            Control.AIRPLANE_MODE, Control.REFRESH_NETWORK, Control.MOBILE_DATA, Control.DATA_SIM, Control.DATA_ROAMING, Control.WIFI, Control.LOCATION, Control.RESTART,
        ) + NETWORK_MODES
    }
}
