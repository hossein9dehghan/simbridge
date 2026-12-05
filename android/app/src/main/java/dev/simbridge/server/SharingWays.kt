package dev.simbridge.server

import dev.simbridge.link.sharing.SharingPort
import dev.simbridge.protocol.v1.BluetoothSharing
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.VpnSharing

/** The ways of internet sharing together, as the iPhones know them. */
internal class SharingWays(
    private val wifi: SharingControl,
    private val bluetooth: SharingControl,
    /** Of this phone over Bluetooth, empty when Android does not say. */
    private val name: () -> String,
    private val vpn: () -> VpnSharing,
) : SharingPort {
    override fun state(): SharingState = wifi.state().toBuilder().setBluetooth(bluetooth()).setVpn(vpn()).build()

    fun bluetooth(): BluetoothSharing {
        val state = bluetooth.state()
        return BluetoothSharing.newBuilder().setState(state.state).setFailure(state.failure).setFailureCode(state.failureCode)
            .setClientsKnown(state.clientsKnown).setClients(state.clients).setEndsInS(state.endsInS).setUndoInS(bluetooth.undoS).setName(name()).build()
    }

    override fun switch(on: Boolean) = wifi.switch(on)
    override fun switchBluetooth(on: Boolean) = bluetooth.switch(on)

    override fun look() = both { look() }
    override fun seen() = both { seen() }
    override fun watch(watching: Boolean) = both { watch(watching) }

    /** The page is shown. */
    fun show(shown: Boolean) = both { show(shown) }
    fun setMinutes(minutes: Int) = both { setMinutes(minutes) }
    fun onTimer() = both { onTimer() }
    fun onHint() = both { onHint() }

    private fun both(action: SharingControl.() -> Unit) {
        wifi.action()
        bluetooth.action()
    }
}
