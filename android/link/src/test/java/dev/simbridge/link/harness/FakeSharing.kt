package dev.simbridge.link.harness

import dev.simbridge.link.sharing.SharingPort
import dev.simbridge.protocol.v1.BluetoothSharing
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.SharingState.Failure
import dev.simbridge.protocol.v1.SharingState.State
import dev.simbridge.protocol.v1.VpnSharing

/** A hotspot that is none: 0.8 s to start, 0.4 s to stop. Its name and password are invented. Thread-safe. */
internal class FakeSharing(
    private val after: (Long, () -> Unit) -> Unit = { _, _ -> },
    private val changed: () -> Unit = {},
    private val out: (String) -> Unit = {},
) : SharingPort {
    private var now: SharingState = SharingState.newBuilder().setState(State.OFF).setSsid("Harness hotspot").setPassphrase("harness-pass")
        .setSecurity(SharingState.Security.WPA2).setClientsKnown(true).setInternet(SharingState.Internet.MOBILE).setMayDropWifi(true)
        .setBluetooth(BluetoothSharing.newBuilder().setState(State.OFF).setName("Harness phone")).setVpn(VpnSharing.newBuilder().setState(VpnSharing.State.NOT_ALLOWED)).build()
    private var next = "works"
    private var round = 0
    private val off get() = now.state in setOf(State.OFF, State.FAILED)

    var watched = false
        private set
    var looks = 0
        private set
    val switches = ArrayList<Boolean>()
    val bluetoothSwitches = ArrayList<Boolean>()
    var proofs = 0
        private set

    @Synchronized
    override fun state(): SharingState = now

    @Synchronized
    override fun look() {
        looks++
    }

    @Synchronized
    override fun watch(watching: Boolean) {
        watched = watching
        out("SHARING watched=$watching")
    }

    @Synchronized
    fun set(edit: SharingState.Builder.() -> Unit) {
        now = now.toBuilder().apply(edit).build()
        changed()
    }

    @Synchronized
    override fun switch(on: Boolean) {
        switches += on
        val mine = ++round
        when {
            now.state == State.NEEDS_SERVER || now.state == State.UNSUPPORTED -> return
            on && !off -> return
            !on && off -> return
            on -> {
                set { setState(State.STARTING).clearFailure().clearFailureCode() }
                val outcome = next
                next = "works"
                if (outcome != "never") after(START_MS) { finish(mine, outcome) }
            }
            else -> {
                set { setState(State.STOPPING) }
                after(STOP_MS) { if (mine == round) end(null) }
            }
        }
    }

    /** At once. */
    @Synchronized
    override fun switchBluetooth(on: Boolean) {
        bluetoothSwitches += on
        bluetooth { setState(if (on) State.ON else State.OFF).setUndoInS(if (on) 60 else 0) }
        report()
    }

    @Synchronized
    override fun seen() {
        proofs++
        if (now.bluetooth.undoInS > 0) bluetooth { clearUndoInS() }
    }

    fun bluetooth(edit: BluetoothSharing.Builder.() -> Unit) = set { setBluetooth(bluetooth.toBuilder().apply(edit)) }
    fun vpn(edit: VpnSharing.Builder.() -> Unit) = set { setVpn(vpn.toBuilder().apply(edit)) }

    private fun finish(mine: Int, outcome: String) {
        if (mine != round) return
        when (outcome) {
            "works" -> set { setState(State.ON).setBand(SharingState.Band.GHZ_2).setClients(0) }
            "carrier" -> end(Failure.CARRIER, 11)
            "wifi" -> end(Failure.WIFI, 5)
            else -> end(Failure.NOT_ALLOWED, 14)
        }
        report()
    }

    private fun end(failure: Failure?, code: Int = 0) {
        set { setState(if (failure == null) State.OFF else State.FAILED).setFailure(failure ?: Failure.FAILURE_UNSPECIFIED).setFailureCode(code).clearBand().setClients(0).setEndsInS(0) }
        report()
    }

    private fun report() = out("SHARING ${now.state} failure=${now.failure} clients=${now.clients} next=$next")

    /** On the phone itself. */
    @Synchronized
    fun command(words: List<String>) {
        val value = words.getOrNull(1).orEmpty()
        when (words.getOrNull(0)) {
            "on" -> set { round++; setState(State.ON).clearFailure().setBand(SharingState.Band.GHZ_2) }
            "off" -> { round++; end(null) }
            "clients" -> set { setClients(value.toIntOrNull() ?: 0) }
            "next" -> next = value
            "internet" -> set {
                setInternet(
                    when (value) {
                        "none" -> SharingState.Internet.NO_INTERNET
                        "other" -> SharingState.Internet.OTHER_NETWORK
                        else -> SharingState.Internet.MOBILE
                    },
                )
            }
            "server" -> set {
                setState(
                    when (value) {
                        "off" -> State.NEEDS_SERVER
                        "unsupported" -> State.UNSUPPORTED
                        else -> State.OFF
                    },
                )
            }
            "network" -> set {
                if (value == "unknown") setNetworkUnknown(true).clearSsid().clearPassphrase() else setNetworkUnknown(false).setSsid("Harness hotspot").setPassphrase("harness-pass")
            }
            "bluetooth" -> bluetooth { setState(if (value == "on") State.ON else State.OFF).clearUndoInS() }
            "undone" -> bluetooth { setState(State.FAILED).setFailure(Failure.UNDONE).clearUndoInS() }
            "vpn" -> vpn {
                setState(
                    when (value) {
                        "on" -> VpnSharing.State.ON
                        "none" -> VpnSharing.State.NO_VPN
                        "allowed" -> VpnSharing.State.NOT_SHARED
                        else -> VpnSharing.State.NOT_ALLOWED
                    },
                ).setPacUrl(if (value == "on" || value == "none") "http://192.168.43.1:8787/proxy.pac" else "")
            }
            "ends" -> set { setEndsInS(value.toIntOrNull() ?: 0) }
        }
        report()
    }

    private companion object {
        const val START_MS = 800L
        const val STOP_MS = 400L
    }
}
