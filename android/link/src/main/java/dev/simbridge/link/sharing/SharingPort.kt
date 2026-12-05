package dev.simbridge.link.sharing

import dev.simbridge.protocol.v1.SharingState

/**
 * The phone's internet sharing, over its Wi-Fi hotspot and Bluetooth. Methods return at once and may be called from any thread. The app calls
 * `SimBridgeLink.onSharingChanged` when [state] may answer differently.
 */
interface SharingPort {
    /** Holds the hotspot's name and password: never log or store it. */
    fun state(): SharingState

    /** The iPhone's user wants it so; [state] answers accordingly at once, and nothing is touched before this call has returned. */
    fun switch(on: Boolean)

    /** The same over Bluetooth. */
    fun switchBluetooth(on: Boolean)

    /** Looks again soon, for somebody who asks. */
    fun look()

    /** An iPhone has just asked, so the link works also after what was switched on last. */
    fun seen()

    /** An iPhone wants to hear of changes. */
    fun watch(watching: Boolean)
}
