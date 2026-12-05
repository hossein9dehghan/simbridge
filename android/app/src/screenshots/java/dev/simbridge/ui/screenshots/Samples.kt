package dev.simbridge.ui.screenshots

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import dev.simbridge.R
import dev.simbridge.adb.AdbSetupState
import dev.simbridge.checkup.Checkup
import dev.simbridge.checkup.CheckupFacts
import dev.simbridge.checkup.SoundSeen
import dev.simbridge.link.BatteryState
import dev.simbridge.link.LinkState
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.files.FileTransfer
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.VpnSharing
import dev.simbridge.server.Block
import dev.simbridge.server.Did
import dev.simbridge.server.ServerLink
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.PairingProgress
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.QrCode
import dev.simbridge.ui.QrPicture
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Controls
import dev.simbridge.ui.model.Extras
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.Mirror
import dev.simbridge.ui.model.Privacy
import dev.simbridge.ui.model.Rows
import dev.simbridge.ui.screens.AboutScreen
import dev.simbridge.ui.screens.CheckupScreen
import dev.simbridge.ui.screens.ControlsScreen
import dev.simbridge.ui.screens.FilesScreen
import dev.simbridge.ui.screens.GuideScreen
import dev.simbridge.ui.screens.HistoryScreen
import dev.simbridge.ui.screens.HomeScreen
import dev.simbridge.ui.screens.IphonesScreen
import dev.simbridge.ui.screens.Licence
import dev.simbridge.ui.screens.LicenceScreen
import dev.simbridge.ui.screens.MirrorScreen
import dev.simbridge.ui.screens.PairScreen
import dev.simbridge.ui.screens.PermissionsScreen
import dev.simbridge.ui.screens.PrivacyScreen
import dev.simbridge.ui.screens.QR_MARGIN_DP
import dev.simbridge.ui.screens.RowsScreen
import dev.simbridge.ui.screens.RulesScreen
import dev.simbridge.ui.screens.SendScreen
import dev.simbridge.ui.screens.SendUi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.role.Role
import dev.simbridge.role.RoleScreen
import dev.simbridge.ui.remote.PairStage
import dev.simbridge.ui.remote.RemoteActions
import dev.simbridge.ui.remote.RemoteHomeScreen
import dev.simbridge.ui.remote.RemotePairScreen
import dev.simbridge.ui.remote.RemoteUi
import dev.simbridge.ui.screens.SetupScreen
import dev.simbridge.ui.screens.SharingScreen
import dev.simbridge.ui.screens.SleepScreen
import dev.simbridge.ui.screens.SoundScreen
import dev.simbridge.ui.screens.WelcomeScreen

/** Invented phones and carriers. */
internal object Samples {
    private val actions = object : Actions {}
    private val granted = PermissionStep.entries.associateWith { Facts.Permission(PermissionStep.State.GRANTED) }
    private val asking = PermissionStep.entries.associateWith { Facts.Permission(PermissionStep.State.ASK) }
    private const val DAY = 1_795_400_000_000L

    val ready = Facts(
        linkEnabled = true,
        link = LinkState(LinkState.Phase.ON, LinkState.Bluetooth.READY, wifi = true, connections = mapOf("a" to setOf(TransportKind.TCP, TransportKind.GATT))),
        phones = Facts.Phones.Loaded(listOf(Facts.Phone("a", DAY))),
        permissions = granted,
        callControl = true,
        server = Facts.Server(true, Supervisor.State.CONNECTED, "Connected to the server.", "protocol_min: 1\nuid: 2000\nuptime_s: 8123\nping: ok"),
        adbPaired = true, developerOptions = true, wirelessDebugging = true, codeNotifications = true, wifi = true,
        device = Facts.Device("My Android", Facts.Battery(82, false), Facts.Sims.Known(listOf(Facts.Sim(1, "Northline", 4), Facts.Sim(2, "Vela Mobile", 2)))),
    )
    private val fresh = ready.copy(
        linkEnabled = false, link = LinkState(), phones = Facts.Phones.Loaded(emptyList()), permissions = asking, callControl = false,
        server = Facts.Server(), adbPaired = false, developerOptions = false, wirelessDebugging = false, codeNotifications = false,
        device = ready.device.copy(sims = Facts.Sims.NotAllowed),
    )
    private fun Facts.waiting(block: Block) = copy(
        server = Facts.Server(true, Supervisor.State.WAITING, block.says, block = block),
        wifi = block != Block.NO_WIFI, wirelessDebugging = false, developerOptions = block != Block.DEVELOPER_OFF,
    )
    val byItself = ready.copy(secureSettings = true, recovery = Facts.Recovery(allowed = true, pairingExpires = false))
    private fun did(did: Did) = byItself.copy(recovery = byItself.recovery.copy(did = did))
    private fun Facts.server(state: Supervisor.State, detail: String = "") = copy(server = Facts.Server(true, state, detail))
    private val away = ready.copy(link = ready.link.copy(connections = emptyMap(), lastEnd = LinkState.End(TransportKind.GATT, CloseReason.IDLE_TIMEOUT)))
    private val silent = ready.copy(server = Facts.Server(), adbPaired = false, developerOptions = false, wirelessDebugging = false)
    private val some = fresh.copy(
        permissions = asking + (PermissionStep.BLUETOOTH to Facts.Permission(PermissionStep.State.GRANTED)) + (PermissionStep.SMS to Facts.Permission(PermissionStep.State.GRANTED)) +
            (PermissionStep.PHONE to Facts.Permission(PermissionStep.State.ASK, refused = true)) + (PermissionStep.CALL_LOG to Facts.Permission(PermissionStep.State.SETTINGS, refused = true)),
    )

    private fun home(facts: Facts): @Composable () -> Unit = { HomeScreen(facts, actions) {} }
    private fun guide(facts: Facts): @Composable () -> Unit = { GuideScreen(facts, actions, {}, {}) }
    private fun sound(facts: Facts): @Composable () -> Unit = { SoundScreen(facts, actions, {}, {}) }
    private val shared = Facts.Sharing(
        SharingState.State.ON, network = Facts.Network("Sample hotspot", "not-a-real-one", SharingState.Security.WPA2), clients = 1,
        internet = SharingState.Internet.MOBILE, switchable = true, bluetooth = Facts.Sharing.Bluetooth(SharingState.State.OFF, name = "Sample phone", switchable = true),
    )
    private val bluetoothOn = Facts.Sharing.Bluetooth(SharingState.State.ON, clients = 1, name = "Sample phone", switchable = true)
    private val vpnOn = Facts.Sharing.Vpn(VpnSharing.State.ON, "http://192.168.43.1:8787/proxy.pac")
    private fun sharing(sharing: Facts.Sharing): @Composable () -> Unit = { SharingScreen(ready.copy(sharing = sharing), actions, {}, {}) }
    private fun checkup(facts: CheckupFacts): @Composable () -> Unit = { CheckupScreen(ready.copy(checkup = Checkup.items(facts)), actions, {}, {}) }
    private val checked = CheckupFacts(sound = SoundSeen(1, 2), keyDays = 2)
    private fun iphones(facts: Facts): @Composable () -> Unit = { IphonesScreen(facts, actions, {}, {}) }
    private fun asleep(battery: BatteryState, restricted: Boolean = false, later: Boolean = false) = ready.copy(sleep = Facts.Sleep(battery, restricted, later))
    private fun sleep(facts: Facts, samsung: Boolean = false): @Composable () -> Unit = { SleepScreen(facts, actions, {}, samsung) }
    private fun history(history: Facts.History): @Composable () -> Unit = { HistoryScreen(history, actions, {}, nowMs = DAY + 3_600_000) }

    /** [ago] in minutes. */
    private fun event(ago: Int, event: LinkEvent, over: TransportKind? = null, end: SessionEnd? = null) = HistoryEntry(DAY - ago * 60_000L, event, over, end)
    private val events = listOf(
        event(4_400, LinkEvent.PROCESS_START),
        event(4_399, LinkEvent.ADVERTISING_ON),
        event(1_520, LinkEvent.SESSION_OPENED, TransportKind.GATT),
        event(1_500, LinkEvent.ADAPTER_OFF),
        event(1_500, LinkEvent.ADVERTISING_OFF),
        event(1_500, LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.PEER),
        event(1_440, LinkEvent.ADAPTER_ON),
        event(1_440, LinkEvent.ADVERTISING_FAILED),
        event(90, LinkEvent.CONNECTED),
        event(90, LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.HANDSHAKE),
        event(88, LinkEvent.SESSION_OPENED, TransportKind.TCP),
        event(40, LinkEvent.RESEND),
        event(39, LinkEvent.SESSION_CLOSED, TransportKind.TCP, SessionEnd.SILENCE),
        event(21, LinkEvent.SESSION_CLOSED, TransportKind.GATT, SessionEnd.NO_ACK),
        event(20, LinkEvent.SERVER_REOPENED),
        event(19, LinkEvent.WAKE_LOCK_OVER_LIMIT),
        event(0, LinkEvent.SESSION_OPENED, TransportKind.GATT),
    )
    private fun pair(progress: PairingProgress): @Composable () -> Unit = { PairScreen(progress, picture.side, code, {}, {}) }

    /** Not a pairing; made like one, for a screen of 411 dp with 1.5 pixels each. */
    private val picture = QrPicture.pixels(QrCode.encode("A sample. It pairs nothing. ".repeat(5).toByteArray()), ((411 - QR_MARGIN_DP) * 1.5f).toInt())
    private val code: DrawScope.() -> Unit = {
        drawImage(Bitmap.createBitmap(picture.argb, picture.side, picture.side, Bitmap.Config.ARGB_8888).asImageBitmap())
    }

    private val wirelessOn = silent.copy(developerOptions = true, wirelessDebugging = true)

    private fun transfer(incoming: Boolean, name: String, size: Long, state: FileState.State, moved: Long = 0, failure: FileState.Failure = FileState.Failure.FAILURE_UNSPECIFIED) =
        FileTransfer::class.java.declaredConstructors.single { it.parameterCount == 8 }.apply { isAccessible = true }.newInstance("a", name, incoming, name, size, state, moved, failure) as FileTransfer
    val transfers = listOf(
        transfer(true, "IMG_2041.HEIC", 2_400_000, FileState.State.ASKING),
        transfer(true, "Presentation of the long evening, final version.pdf", 18_000_000, FileState.State.RUNNING, 7_600_000),
        transfer(false, "عکس خانوادگی.jpg", 900_000, FileState.State.ASKING),
        transfer(true, "video.mov", 320_000_000, FileState.State.FAILED, failure = FileState.Failure.NO_SPACE),
        transfer(false, "notes.txt", 12_000, FileState.State.DONE, 12_000),
    )
    private val apps = listOf(Mirror.App("a", "Sample Chat", true, true), Mirror.App("b", "Sample Bank", true, false), Mirror.App("c", "Weather", false, false), Mirror.App("d", "نمونه", false, false))

    /** In every language and mode. */
    private val simPhone = SimPhone(dev.simbridge.protocol.crypto.SoftwareKeyAgreement.generate().publicKey, ByteArray(16), "k", true, DAY, name = "My Android")
    private fun remote(state: RemoteState, phones: List<SimPhone> = listOf(simPhone), allowed: Boolean = true, on: Boolean = true): @Composable () -> Unit =
        { RemoteHomeScreen(RemoteUi(state, phones, PhoneSnapshot(battery = 71), allowed, on), object : RemoteActions {}) }
    private fun remotePair(stage: PairStage, camera: Boolean): @Composable () -> Unit = { RemotePairScreen(stage, camera, {}, {}, {}, {}, {}, {}) { Box(Modifier.fillMaxSize().background(Color.DarkGray)) } }

    val main: Map<String, @Composable () -> Unit> = linkedMapOf(
        "welcome" to { WelcomeScreen {} },
        "home-ready" to home(ready),
        "home-waiting" to home(away),
        "home-setup-sound" to home(silent),
        "setup" to { SetupScreen(some.copy(linkEnabled = true, link = LinkState(LinkState.Phase.ON, LinkState.Bluetooth.READY, true), permissions = granted), actions, {}, {}) },
        "permissions" to { PermissionsScreen(some.copy(sleep = Facts.Sleep(BatteryState.NOT_ASKED)), actions, {}, {}) },
        "guide-why" to guide(silent.copy(wifi = false)),
        "guide-developer" to guide(silent),
        "guide-wireless" to guide(silent.copy(developerOptions = true)),
        "guide-code" to guide(wirelessOn.copy(setup = AdbSetupState.Snapshot(AdbSetupState.Phase.WORKING, "Pairing dialog found."))),
        "guide-done" to guide(ready),
        "sound-ready" to sound(ready),
        "sound-wireless-off" to sound(ready.waiting(Block.OFF)),
        "sound-restarted" to sound(did(Did.TURNED_ON)),
        "sharing-on" to sharing(shared),
        "checkup" to checkup(checked.copy(exempt = false, keyDays = 6, silenceKnown = false, permissions = mapOf(CheckupItem.Check.PERMISSION_CALLS to CheckupFacts.Allowed.SOME))),
        "iphones" to iphones(ready.copy(phones = Facts.Phones.Loaded(listOf(Facts.Phone("a", DAY), Facts.Phone("b", DAY - 9_000_000_000))))),
        "pair" to pair(PairingProgress.Showing(287)),
        "pair-done" to pair(PairingProgress.Paired),
        "sleep" to sleep(asleep(BatteryState.NOT_ASKED), samsung = true),
        "history" to history(Facts.History.Loaded(events)),
        "files" to { FilesScreen(ready.copy(link = ready.link.copy(files = transfers)), actions) {} },
        "mirror" to { MirrorScreen(ready.copy(extras = Extras(mirror = Mirror(true, true, apps))), actions, {}) },
        "controls" to { ControlsScreen(ready.copy(extras = Extras(controls = Controls(on = true, last = Controls.Last(R.string.control_flashlight, R.string.control_on, DAY)))), actions) {} },
        "rows" to { RowsScreen(ready.copy(extras = Extras(rows = Rows(messages = true, messagesAllowed = true, calls = true, callsAllowed = true))), actions) {} },
        "rules" to { RulesScreen(ready.copy(link = ready.link.copy(screening = LinkState.Screening(4), scheduled = 2), extras = Extras(exactAlarms = false)), actions) {} },
        "privacy" to { PrivacyScreen(ready.copy(extras = Extras(privacy = Privacy(DAY, 1_234_567, 48_000_000, 52_400_000, 0))), actions) {} },
        "send" to { SendScreen(SendUi.Choose(3, listOf(Facts.Phone("a", DAY), Facts.Phone("b", DAY - 9_000_000_000))), {}, {}, {}) },
        "renew" to { GuideScreen(ready, actions, {}, {}, renew = true) },
        "about" to { AboutScreen(actions, {}, {}) },
    )

    /** The other states, in English and Persian, light. */
    val states: Map<String, @Composable () -> Unit> = linkedMapOf(
        "home-off" to home(ready.copy(linkEnabled = false, link = LinkState())),
        "home-starting" to home(ready.copy(link = LinkState())),
        "home-failed" to home(ready.copy(link = LinkState(LinkState.Phase.FAILED))),
        "home-loading" to home(ready.copy(phones = Facts.Phones.Loading, device = ready.device.copy(battery = Facts.Battery(14, false)))),
        "home-unreadable" to home(ready.copy(phones = Facts.Phones.Unreadable)),
        "home-unpaired" to home(ready.copy(phones = Facts.Phones.Loaded(emptyList()), link = ready.link.copy(connections = emptyMap()))),
        "home-bluetooth-denied" to home(away.copy(link = away.link.copy(bluetooth = LinkState.Bluetooth.NO_PERMISSION))),
        "home-bluetooth-off" to home(away.copy(link = away.link.copy(bluetooth = LinkState.Bluetooth.ADAPTER_OFF), wifi = false)),
        "home-permissions" to home(ready.copy(permissions = granted + (PermissionStep.SMS to Facts.Permission(PermissionStep.State.SETTINGS, true)) + (PermissionStep.PHONE to Facts.Permission(PermissionStep.State.ASK)), device = ready.device.copy(sims = Facts.Sims.NotAllowed))),
        "home-sound-problem" to home(ready.copy(wifi = false).server(Supervisor.State.BACKOFF, "Wireless debugging was not found.")),
        "home-two-iphones" to home(ready.copy(phones = Facts.Phones.Loaded(listOf(Facts.Phone("a", DAY), Facts.Phone("b", DAY - 9_000_000_000))), device = ready.device.copy(battery = Facts.Battery(64, true), sims = Facts.Sims.Known(emptyList())))),
        "home-sleep" to home(asleep(BatteryState.NOT_ASKED)),
        "home-restricted" to home(asleep(BatteryState.ASKED, restricted = true)),
        "home-sleep-later" to home(asleep(BatteryState.ASKED, later = true)),
        "sleep-allowed" to sleep(ready),
        "sleep-asked" to sleep(asleep(BatteryState.ASKED)),
        "sleep-restricted" to sleep(asleep(BatteryState.ASKED, restricted = true)),
        "history-loading" to history(Facts.History.Unread),
        "history-empty" to history(Facts.History.Loaded(emptyList())),
        "history-unreadable" to history(Facts.History.Unreadable),
        "history-many-long" to history(Facts.History.Loaded(List(5) { events }.flatten())),
        "setup-done" to { SetupScreen(ready, actions, {}, {}) },
        "permissions-all" to { PermissionsScreen(ready, actions, {}, {}) },
        "guide-no-notifications" to guide(silent.copy(codeNotifications = false)),
        "guide-wrong-code" to guide(wirelessOn.copy(setup = AdbSetupState.Snapshot(AdbSetupState.Phase.WORKING, "The code was not accepted."))),
        "guide-start" to guide(wirelessOn.copy(adbPaired = true)),
        "sharing-off" to sharing(shared.copy(state = SharingState.State.OFF, clients = null)),
        "sharing-starting" to sharing(shared.copy(state = SharingState.State.STARTING, clients = null)),
        "sharing-carrier" to sharing(shared.copy(state = SharingState.State.FAILED, failure = SharingState.Failure.CARRIER)),
        "sharing-unsupported" to sharing(shared.copy(state = SharingState.State.UNSUPPORTED)),
        "sharing-no-helper" to sharing(Facts.Sharing()),
        "sharing-on-no-helper-long" to sharing(shared.copy(network = null, switchable = false, clients = null, mayDropWifi = true)),
        "sharing-timer-long" to sharing(shared.copy(minutes = 60, endsInMinutes = 41, mayDropWifi = true, internet = SharingState.Internet.NO_INTERNET)),
        "sharing-bluetooth-long" to sharing(shared.copy(bluetooth = bluetoothOn, vpn = vpnOn)),
        "sharing-no-vpn-long" to sharing(
            shared.copy(
                bluetooth = bluetoothOn.copy(state = SharingState.State.FAILED, failure = SharingState.Failure.UNDONE), vpn = vpnOn.copy(state = VpnSharing.State.NO_VPN),
            ),
        ),
        "sound-off" to sound(silent),
        "sound-silence-long" to sound(ready.copy(silence = Facts.Silence(known = true))),
        "sound-starting" to sound(ready.server(Supervisor.State.STARTING)),
        "sound-no-wifi" to sound(ready.copy(wifi = false).server(Supervisor.State.BACKOFF)),
        "sound-restart-no-wifi" to sound(byItself.waiting(Block.NO_WIFI)),
        "sound-restart-developer-off" to sound(byItself.waiting(Block.DEVELOPER_OFF)),
        "sound-restart-switched-off" to sound(byItself.waiting(Block.SWITCHED_OFF)),
        "sound-restart-other-wifi" to sound(byItself.waiting(Block.OTHER_WIFI)),
        "sound-restart-not-here" to sound(byItself.waiting(Block.NOT_HERE)),
        "restart-moment-long" to sound(did(Did.MOMENT).server(Supervisor.State.STARTING)),
        "restart-off-again-long" to sound(did(Did.OFF_AGAIN).copy(wirelessDebugging = false)),
        "restart-unused-long" to sound(ready.copy(secureSettings = true)),
        "renew-on-long" to sound(byItself.copy(recovery = byItself.recovery.copy(pairingExpires = true), renewal = ServerLink.Renewal(true, DAY))),
        "renew-failed-long" to sound(byItself.copy(recovery = byItself.recovery.copy(pairingExpires = true), renewal = ServerLink.Renewal(true, DAY, true))),
        "restart-missed-long" to sound(ready.waiting(Block.OFF).copy(recovery = Facts.Recovery(missed = true, pairingExpires = true))),
        "home-restart-no-wifi" to home(byItself.waiting(Block.NO_WIFI)),
        "home-restart-wireless-off" to home(ready.waiting(Block.OFF)),
        "home-restart-switched-off" to home(byItself.waiting(Block.SWITCHED_OFF)),
        "home-restart-not-here" to home(byItself.waiting(Block.NOT_HERE)),
        "sound-forgotten" to sound(ready.server(Supervisor.State.BACKOFF, "adbd does not know this app.")),
        "checkup-fine-long" to checkup(checked),
        "checkup-much-long" to checkup(
            CheckupFacts(
                linkEnabled = false, bluetooth = LinkState.Bluetooth.OFF, wifiOn = false, wifiConnected = false, restricted = true, sims = 0, callControl = false,
                permissions = CheckupItem.Check.values().associateWith { CheckupFacts.Allowed.NONE }, helper = Supervisor.State.WAITING, block = Block.OFF, wirelessDebugging = false,
                returns = false, keyDays = null, sound = SoundSeen(1, 0), silenceWanted = false,
            ),
        ),
        "files-empty" to { FilesScreen(ready, actions) {} },
        "mirror-off" to { MirrorScreen(ready, actions, {}) },
        "mirror-access-long" to { MirrorScreen(ready.copy(extras = Extras(mirror = Mirror(true, false, null))), actions, {}, restrictedStep = true) },
        "controls-off" to { ControlsScreen(ready, actions) {} },
        "rows-off" to { RowsScreen(ready, actions) {} },
        "rows-missing-long" to { RowsScreen(ready.copy(extras = Extras(rows = Rows(messages = true, calls = true, helper = false))), actions) {} },
        "controls-no-helper-long" to { ControlsScreen(ready.copy(extras = Extras(controls = Controls(on = true, helper = false))), actions) {} },
        "rules-active" to { RulesScreen(ready.copy(link = ready.link.copy(screening = LinkState.Screening(1, rejects = true, paused = true)), extras = Extras(screening = SimBridgeLink.Screening.ACTIVE)), actions) {} },
        "privacy-unknown" to { PrivacyScreen(ready, actions) {} },
        "send-off" to { SendScreen(SendUi.LinkOff, {}, {}, {}) },
        "send-preparing" to { SendScreen(SendUi.Preparing(1, 3), {}, {}, {}) },
        "send-done" to { SendScreen(SendUi.Done(2, 1, 0, 1), {}, {}, {}) },
        "checkup-key-over" to checkup(checked.copy(keyDays = 8)),
        "home-checkup" to home(ready.copy(checkup = Checkup.items(checked.copy(exempt = false)))),
        "iphones-empty" to iphones(fresh),
        "iphones-loading" to iphones(ready.copy(phones = Facts.Phones.Loading)),
        "iphones-unreadable" to iphones(ready.copy(phones = Facts.Phones.Unreadable)),
        "iphones-no-wifi" to iphones(away.copy(wifi = false, link = away.link.copy(bluetooth = LinkState.Bluetooth.ADAPTER_OFF))),
        "pair-preparing" to pair(PairingProgress.Preparing),
        "pair-expired" to pair(PairingProgress.Expired),
        "pair-failed" to pair(PairingProgress.Failed),
        "role-first" to { RoleScreen(null, false, {}, {}, null) },
        "role-change" to { RoleScreen(Role.SIM, false, {}, {}, {}) },
        "role-changing" to { RoleScreen(Role.SECOND, true, {}, {}, {}) },
        "remote-none" to remote(RemoteState(RemoteState.Phase.UNPAIRED), phones = emptyList()),
        "remote-connected" to remote(RemoteState(RemoteState.Phase.CONNECTED, simPhone.id, 1, TransportKind.TCP)),
        "remote-searching" to remote(RemoteState(RemoteState.Phase.SEARCHING, simPhone.id, bluetooth = BlePower.OFF)),
        "remote-forgotten" to remote(RemoteState(RemoteState.Phase.SEARCHING, simPhone.id, seemsForgotten = true)),
        "remote-not-allowed" to remote(RemoteState(RemoteState.Phase.SEARCHING, simPhone.id), allowed = false),
        "remote-off" to remote(RemoteState(), on = false),
        "remote-scan" to remotePair(PairStage.Scanning, camera = true),
        "remote-scan-no-camera" to remotePair(PairStage.Scanning, camera = false),
        "remote-scan-other" to remotePair(PairStage.OtherCode, camera = true),
        "remote-pairing" to remotePair(PairStage.Pairing, camera = true),
        "remote-pair-failed" to remotePair(PairStage.Failed(PairingProblem.EXPIRED), camera = true),
        "remote-pair-done" to remotePair(PairStage.Paired, camera = true),
        "licence" to { LicenceScreen(Licence.NOTICE.name) {} },
    ) + CallSamples.all
}
