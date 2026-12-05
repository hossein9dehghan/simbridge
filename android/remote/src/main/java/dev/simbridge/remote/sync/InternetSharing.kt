package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.BluetoothSharing
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.SharingRequest
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.VpnSharing
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The SIM phone's Wi-Fi hotspot and the same over Bluetooth, switched from here, and what it says of its VPN (sharing.md), as the iPhone's InternetSharing. Name and
 * password stay in memory, are not logged, and go with the pairing. On [scope]'s single thread.
 */
class InternetSharing(private val scope: CoroutineScope, private val link: PhoneLink, private val timing: Timing = Timing()) {
    class Timing(
        /** OFF that cannot be done leaves the state ON. */
        val offMs: Long = 15_000,
        /** STARTING is followed by ON or FAILED within 30 s. */
        val startMs: Long = 35_000,
        /** While the phone would take sharing over Bluetooth back: it wants to hear from here. */
        val proofMs: Long = 6_000,
    )

    enum class Phase {
        OFF, STARTING, ON, STOPPING, FAILED, UNSUPPORTED, NEEDS_SERVER;

        val isOn get() = this == ON || this == STARTING
        val isBusy get() = this == STARTING || this == STOPPING

        companion object {
            fun of(state: SharingState.State): Phase? = when (state) {
                SharingState.State.OFF -> OFF
                SharingState.State.STARTING -> STARTING
                SharingState.State.ON -> ON
                SharingState.State.STOPPING -> STOPPING
                SharingState.State.FAILED -> FAILED
                SharingState.State.UNSUPPORTED -> UNSUPPORTED
                SharingState.State.NEEDS_SERVER -> NEEDS_SERVER
                else -> null
            }
        }
    }

    enum class Failure {
        NOT_ALLOWED, CARRIER, WIFI, BLUETOOTH, TIMEOUT, UNDONE, OTHER;

        companion object {
            fun of(f: SharingState.Failure) = when (f) {
                SharingState.Failure.NOT_ALLOWED -> NOT_ALLOWED
                SharingState.Failure.CARRIER -> CARRIER
                SharingState.Failure.WIFI -> WIFI
                SharingState.Failure.BLUETOOTH -> BLUETOOTH
                SharingState.Failure.TIMEOUT -> TIMEOUT
                SharingState.Failure.UNDONE -> UNDONE
                else -> OTHER
            }
        }
    }

    enum class Internet { UNKNOWN, OFFLINE, MOBILE, OTHER }

    /** The same over Bluetooth. */
    data class Bluetooth(
        val phase: Phase, val failure: Failure? = null, val devices: Int? = null, val endsInS: Int? = null,
        /** The phone takes it back then, unless it hears from here. */
        val undoInS: Int? = null,
        /** Of the phone, as it is in the list of Bluetooth devices. */
        val name: String = "",
    ) {
        companion object {
            fun of(m: BluetoothSharing): Bluetooth? {
                val phase = Phase.of(m.state) ?: return null
                return Bluetooth(
                    phase, if (phase == Phase.FAILED) Failure.of(m.failure) else null, if (m.clientsKnown) m.clients else null, m.endsInS.takeIf { it > 0 },
                    m.undoInS.takeIf { it > 0 }, m.name.take(64),
                )
            }
        }
    }

    /** The phone's VPN, for the devices that share its internet. */
    data class Vpn(val phase: Phase, val address: String?, val bluetoothAddress: String?) {
        enum class Phase { NOT_ALLOWED, NOT_SHARED, NO_VPN, ON, FAILED }

        companion object {
            private val PAC = Regex("http://(10|172|192)(\\.[0-9]{1,3}){3}:[0-9]{1,5}/proxy\\.pac")

            fun of(m: VpnSharing): Vpn? {
                val phase = when (m.state) {
                    VpnSharing.State.NOT_ALLOWED -> Phase.NOT_ALLOWED
                    VpnSharing.State.NOT_SHARED -> Phase.NOT_SHARED
                    VpnSharing.State.NO_VPN -> Phase.NO_VPN
                    VpnSharing.State.ON -> Phase.ON
                    VpnSharing.State.FAILED -> Phase.FAILED
                    else -> return null
                }
                return Vpn(phase, address(m.pacUrl), address(m.bluetoothPacUrl))
            }

            /** What the user would type into the settings of a device: nothing but the file of a numbered host in a network at home. */
            fun address(text: String): String? = text.takeIf { it.length <= 64 && PAC.matches(it) }
        }
    }

    data class Hotspot(
        val phase: Phase, val failure: Failure? = null, val name: String = "", val password: String = "",
        /** Android does not let the phone read them. */
        val networkUnknown: Boolean = false, val open: Boolean = false, val devices: Int? = null, val internet: Internet = Internet.UNKNOWN,
        /** The timer set on the SIM phone. */
        val endsInS: Int? = null, val mayDropWifi: Boolean = false,
        /** Null: the phone's app does not know it yet. */
        val bluetooth: Bluetooth? = null, val vpn: Vpn? = null,
    ) {
        val isOn get() = phase.isOn
        val isBusy get() = phase.isBusy

        companion object {
            fun of(m: SharingState): Hotspot? {
                val phase = Phase.of(m.state) ?: return null
                return Hotspot(
                    phase, if (phase == Phase.FAILED) Failure.of(m.failure) else null, m.ssid.take(64), m.passphrase.take(128), m.networkUnknown, m.security == SharingState.Security.OPEN,
                    if (m.clientsKnown) m.clients else null,
                    when (m.internet) {
                        SharingState.Internet.NO_INTERNET -> Internet.OFFLINE
                        SharingState.Internet.MOBILE -> Internet.MOBILE
                        SharingState.Internet.OTHER_NETWORK -> Internet.OTHER
                        else -> Internet.UNKNOWN
                    },
                    m.endsInS.takeIf { it > 0 }, m.mayDropWifi, if (m.hasBluetooth()) Bluetooth.of(m.bluetooth) else null, if (m.hasVpn()) Vpn.of(m.vpn) else null,
                )
            }
        }
    }

    enum class Problem {
        NOT_CONNECTED, NO_ANSWER, TOO_OFTEN,

        /** The phone's app does not know it yet. */
        NEEDS_UPDATE,

        /** Asked to stop, and it is still on. */
        STILL_ON,
    }

    data class State(
        /** Null: not asked yet. */
        val hotspot: Hotspot? = null,
        val problem: Problem? = null,
        val asking: Boolean = false,
        val bluetoothProblem: Problem? = null,
        val askingBluetooth: Boolean = false,
    )

    private val states = MutableStateFlow(State())
    val state: StateFlow<State> get() = states
    var patience: suspend () -> Unit = {}
    private var open = false
    private var session = 0L
    private var watch: Job? = null
    private var bluetoothWatch: Job? = null
    private var proof: Job? = null

    /** The page is looked at. */
    fun opened() {
        open = true
        scope.launch { ask(SharingRequest.Action.GET) }
    }

    fun closed() {
        open = false
    }

    /** The user's touch, never anything else. */
    suspend fun set(on: Boolean) = scope.here {
        update { copy(problem = null) }
        ask(if (on) SharingRequest.Action.ON else SharingRequest.Action.OFF)
        val phase = states.value.hotspot?.phase
        if (!on && states.value.problem == null && (phase == Phase.ON || phase == Phase.STOPPING)) waitForOff()
    }

    /** The same over Bluetooth, only on a phone that told of it. */
    suspend fun setBluetooth(on: Boolean) = scope.here {
        if (states.value.hotspot?.bluetooth == null) return@here
        update { copy(bluetoothProblem = null) }
        bluetoothWatch?.cancel()
        ask(if (on) SharingRequest.Action.BLUETOOTH_ON else SharingRequest.Action.BLUETOOTH_OFF)
        if (on || states.value.bluetoothProblem != null || !bluetoothStillOn()) return@here
        bluetoothWatch = scope.launch {
            delay(timing.offMs)
            if (!bluetoothStillOn()) return@launch
            ask(SharingRequest.Action.GET)
            if (bluetoothStillOn()) update { copy(bluetoothProblem = Problem.STILL_ON) }
        }
    }

    private fun bluetoothStillOn() = states.value.hotspot?.bluetooth?.phase.let { it == Phase.ON || it == Phase.STOPPING }

    /** On every new active session: a wish of before may have been lost with its session. It is asked for, not repeated. */
    fun connected() {
        val h = states.value.hotspot
        val bluetooth = h?.bluetooth?.phase
        if (open || h?.isBusy == true || h?.phase == Phase.ON || bluetooth?.isBusy == true || bluetooth == Phase.ON) scope.launch { ask(SharingRequest.Action.GET) }
    }

    /** The newest one counts, whichever session brought it last. */
    fun receive(message: SharingState, session: Long) {
        if (session < this.session) return
        val new = Hotspot.of(message) ?: return
        this.session = session
        apply(new)
    }

    fun reset() {
        watch?.cancel()
        bluetoothWatch?.cancel()
        proof?.cancel()
        proof = null
        states.value = State()
    }

    private suspend fun ask(action: SharingRequest.Action) {
        val bluetooth = action == SharingRequest.Action.BLUETOOTH_ON || action == SharingRequest.Action.BLUETOOTH_OFF
        val touch = action != SharingRequest.Action.GET
        fun busy(on: Boolean) = if (bluetooth) update { copy(askingBluetooth = on) } else if (touch) update { copy(asking = on) } else Unit
        fun say(problem: Problem?) = if (bluetooth) update { copy(bluetoothProblem = problem) } else update { copy(problem = problem) }
        busy(true)
        try {
            patience()
            val reply = link.request(Envelope.newBuilder().setSharingRequest(SharingRequest.newBuilder().setAction(action)))
            val new = if (reply.hasSharingState()) Hotspot.of(reply.sharingState) else null
            if (new == null) return say(Problem.NEEDS_UPDATE)
            if (!bluetooth && states.value.problem != Problem.STILL_ON) update { copy(problem = null) }
            apply(new)
        } catch (e: LinkFailure) {
            say(
                when {
                    e.isRemote(ProtoError.Code.UNSUPPORTED) -> Problem.NEEDS_UPDATE
                    bluetooth && e.isRemote(ProtoError.Code.INVALID_ARGUMENT) -> Problem.NEEDS_UPDATE
                    e.isRemote(ProtoError.Code.BUSY) -> Problem.TOO_OFTEN
                    e.kind == LinkFailure.Kind.NOT_CONNECTED -> Problem.NOT_CONNECTED
                    // It may have been done: the next session asks.
                    else -> Problem.NO_ANSWER
                },
            )
        } finally {
            busy(false)
        }
    }

    /** The phone switches Bluetooth off again if it does not hear from here after it. */
    private fun prove() {
        if (proof != null || states.value.hotspot?.bluetooth?.undoInS == null) return
        proof = scope.launch {
            delay(timing.proofMs)
            ask(SharingRequest.Action.GET)
            proof = null
            // Not heard there, or too early: once more. Without a link the next session asks.
            if (states.value.problem == null) prove()
        }
    }

    private fun apply(new: Hotspot) {
        val before = states.value.hotspot?.phase
        update {
            copy(
                hotspot = new,
                problem = if (new.phase != Phase.ON && problem == Problem.STILL_ON) null else problem,
                bluetoothProblem = if (new.bluetooth?.phase != Phase.ON && bluetoothProblem == Problem.STILL_ON) null else bluetoothProblem,
            )
        }
        prove()
        if (new.phase == before) return
        watch?.cancel()
        watch = null
        if (new.phase == Phase.STARTING) {
            watch = scope.launch {
                delay(timing.startMs)
                if (states.value.hotspot?.phase == Phase.STARTING) ask(SharingRequest.Action.GET)
            }
        } else if (new.phase == Phase.STOPPING) {
            waitForOff()
        }
    }

    private fun waitForOff() {
        watch?.cancel()
        watch = scope.launch {
            delay(timing.offMs)
            fun stillOn() = states.value.hotspot?.phase.let { it == Phase.ON || it == Phase.STOPPING }
            if (!stillOn()) return@launch
            ask(SharingRequest.Action.GET)
            if (stillOn()) update { copy(problem = Problem.STILL_ON) }
        }
    }

    private inline fun update(change: State.() -> State) {
        states.value = states.value.change()
    }
}

/** The text that cameras understand as a Wi-Fi network. Pure. */
object WifiCode {
    fun text(name: String, password: String, open: Boolean): String =
        if (open) "WIFI:T:nopass;S:${escaped(name)};;" else "WIFI:T:WPA;S:${escaped(name)};P:${escaped(password)};;"

    private fun escaped(text: String) = buildString { text.forEach { if (it in "\\;,\":") append('\\'); append(it) } }
}
