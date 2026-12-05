package dev.simbridge.ui.model

import dev.simbridge.adb.AdbSetupState
import dev.simbridge.checkup.Versions
import dev.simbridge.link.BatteryState
import dev.simbridge.link.LinkState
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.SoundTestState
import dev.simbridge.protocol.v1.VpnSharing
import dev.simbridge.server.Block
import dev.simbridge.server.Did
import dev.simbridge.server.ServerLink
import dev.simbridge.server.SilenceReport
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.PermissionStep

/** Everything the screens know, read from the two halves of the app and from Android. No numbers, names of people or messages. */
internal data class Facts(
    val linkEnabled: Boolean = false,
    val link: LinkState = LinkState(),
    val phones: Phones = Phones.Loading,
    val permissions: Map<PermissionStep, Permission> = emptyMap(),
    val callControl: Boolean = false,
    val server: Server = Server(),
    val setup: AdbSetupState.Snapshot = AdbSetupState.Snapshot(AdbSetupState.Phase.IDLE, "Not started."),
    /** Pairing with this phone's own Wireless debugging has worked before. */
    val adbPaired: Boolean = false,
    /** The user said "not now" to call audio. */
    val soundLater: Boolean = false,
    /** Null: Android does not tell. */
    val developerOptions: Boolean? = null,
    val wirelessDebugging: Boolean? = null,
    val secureSettings: Boolean = false,
    val recovery: Recovery = Recovery(),
    val renewal: ServerLink.Renewal = ServerLink.Renewal(),
    val silence: Silence = Silence(),

    /** The display of this phone stays dark during calls on the iPhone, as far as the user is concerned. */
    val darkScreen: Boolean = true,
    /** Notifications are on, and the channel that asks for the code is not muted. */
    val codeNotifications: Boolean = false,
    val wifi: Boolean = false,
    val device: Device = Device(),
    val sleep: Sleep = Sleep(),
    val history: History = History.Unread,
    val sharing: Sharing = Sharing(),
    /** Everything that SimBridge needs on this phone, the worst first. */
    val checkup: List<CheckupItem> = emptyList(),
    val extras: Extras = Extras(),
    val versions: Versions = Versions(),
    val report: Report = Report.Unread,

    /** An iPhone may include this phone's part in its report. */
    val reportAllowed: Boolean = false,
) {
    /** A problem report. Made only for its page. */
    sealed interface Report {
        data object Unread : Report
        data object Failed : Report
        data class Made(val text: String) : Report
    }

    /** [detail] and [output] are what the server's side says, in English, for "Technical details" only. */
    data class Server(
        val wanted: Boolean = false,
        val state: Supervisor.State = Supervisor.State.OFF,
        val detail: String = "Not started.",
        val output: String = "",
        val block: Block? = null,
    )

    /** After a restart of this phone. [allowed]: Wireless debugging may be turned on, as far as the user is concerned. */
    data class Recovery(
        val allowed: Boolean = false,
        val did: Did = Did.NOTHING,
        /** Android has not told SimBridge of the last restart. */
        val missed: Boolean = false,
        /** Android forgets pairings after a while (7 days in its own code), also used ones. Null: it does not tell. */
        val pairingExpires: Boolean? = null,
    )

    /**
     * This phone during calls on the iPhone. [known]: a way to silence it was found. [hopeless]: none is left to try. [report]: as the helper said it last. [unavailable]: why
     * it cannot be tested now.
     */
    data class Silence(
        val known: Boolean = false, val on: Boolean = true, val hopeless: Boolean = false, val report: SilenceReport? = null,
        val unavailable: SoundTestState.Unavailable = SoundTestState.Unavailable.NEEDS_HELPER,
    )

    /** What Android lets the link do while this phone sleeps. [later]: the user said "not now" on Home. */
    data class Sleep(val battery: BatteryState = BatteryState.EXEMPT, val restricted: Boolean = false, val later: Boolean = false)

    /** Read only for its page. Times and kinds, the oldest first. */
    sealed interface History {
        data object Unread : History
        data object Unreadable : History
        data class Loaded(val entries: List<HistoryEntry>) : History
    }

    /** The hotspot of this phone. [endsInMinutes]: rounded up, null without a timer that runs. */
    data class Sharing(
        val state: SharingState.State = SharingState.State.NEEDS_SERVER,
        val failure: SharingState.Failure = SharingState.Failure.FAILURE_UNSPECIFIED,
        val failureCode: Int = 0,
        val network: Network? = null,
        /** Null: unknown. */
        val clients: Int? = null,
        val internet: SharingState.Internet = SharingState.Internet.INTERNET_UNSPECIFIED,
        val mayDropWifi: Boolean = false,
        val minutes: Int = 0,
        val endsInMinutes: Int? = null,
        /** The helper is connected, so it can be switched from here. */
        val switchable: Boolean = false,
        val bluetooth: Bluetooth = Bluetooth(),
        val vpn: Vpn = Vpn(),
    ) {
        /** The same over Bluetooth. [proving]: it is taken back soon, unless an iPhone is there. */
        data class Bluetooth(
            val state: SharingState.State = SharingState.State.NEEDS_SERVER,
            val failure: SharingState.Failure = SharingState.Failure.FAILURE_UNSPECIFIED,
            val clients: Int? = null,
            val endsInMinutes: Int? = null,
            val proving: Boolean = false,
            val name: String = "",
            val switchable: Boolean = false,
        )

        /** The proxy for the devices that share. The addresses are empty where nothing is shared. */
        data class Vpn(val state: VpnSharing.State = VpnSharing.State.NOT_ALLOWED, val pacUrl: String = "", val bluetoothPacUrl: String = "")
    }

    /** Its `toString` must not print it. */
    class Network(val name: String, val password: String, val security: SharingState.Security) {
        override fun equals(other: Any?) = other is Network && other.name == name && other.password == password && other.security == security
        override fun hashCode() = name.hashCode()
        override fun toString() = "network"
    }

    data class Permission(val state: PermissionStep.State, val refused: Boolean = false)

    sealed interface Phones {
        data object Loading : Phones
        data object Unreadable : Phones
        data class Loaded(val list: List<Phone>) : Phones
    }

    data class Phone(val id: String, val pairedAtMs: Long)

    data class Device(val name: String = "", val battery: Battery? = null, val sims: Sims = Sims.NotAllowed)

    data class Battery(val percent: Int, val charging: Boolean)

    sealed interface Sims {
        /** Needs the phone permission. */
        data object NotAllowed : Sims
        data class Known(val list: List<Sim>) : Sims
    }

    /** [level] 0 to 4, null when Android does not tell. */
    data class Sim(val slot: Int, val name: String, val level: Int?)

    fun granted(step: PermissionStep): Boolean = permissions[step]?.state == PermissionStep.State.GRANTED
}
