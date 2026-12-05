package dev.simbridge.ui.model

import dev.simbridge.adb.AdbSetupState
import dev.simbridge.link.BatteryState
import dev.simbridge.link.LinkState
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.server.Block
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.components.LineState

// From facts to what a screen says. No Android here.

internal enum class Headline { LOADING, OFF, STARTING, FAILED, UNREACHABLE, UNPAIRED, UNREADABLE, WAITING, CONNECTED, READY }

/** The one thing to do. The order is the order of importance. */
internal enum class Task {
    TURN_ON, RESTART_LINK, ALLOW_NEARBY, TURN_ON_BLUETOOTH, READ_PHONES, PAIR, UNRESTRICT, ALLOW_MORE, ALLOW_SLEEP, SET_UP_SOUND, TURN_ON_SOUND, FIX_SOUND,
}

internal data class HomeUi(val headline: Headline, val over: Set<TransportKind>, val line: LineState, val task: Task?, val missing: Int, val sound: Sound)

/** Call audio: whether it works, and if not, why. */
internal sealed interface Sound {
    data object Off : Sound
    data object Starting : Sound
    data object Ready : Sound
    data object Stopping : Sound

    /** This version of Android has no way. */
    data object NotThere : Sound
    data class Problem(val reason: Reason) : Sound

    enum class Reason {
        NO_WIFI, DEVELOPER_OFF, WIRELESS_DEBUGGING_OFF,

        /** Somebody switched it off; we leave it. */
        SWITCHED_OFF,

        /** It is turned on only where it was on before. */
        OTHER_WIFI,

        /** Android asks the user first in this network. */
        NOT_HERE, NOT_FOUND, NOT_PAIRED, NO_ANSWER, NOT_STARTED,
    }
}

/** Without these an iPhone cannot show messages or calls. The others are the user's choice. */
internal val ESSENTIAL: List<PermissionStep> = PermissionStep.entries - PermissionStep.CONTACTS - PermissionStep.SAVE_CONTACTS - PermissionStep.NOTIFICATIONS

internal fun Facts.missingEssential(): List<PermissionStep> = ESSENTIAL.filterNot(::granted)

internal fun Facts.connections(): Set<TransportKind> {
    val known = (phones as? Facts.Phones.Loaded)?.list?.map { it.id }?.toSet().orEmpty()
    return link.connections.filterKeys { it in known }.values.flatten().toSet()
}

internal fun sound(facts: Facts): Sound = if (!facts.versions.helper) Sound.NotThere else when (facts.server.state) {
    Supervisor.State.OFF -> Sound.Off
    Supervisor.State.STOPPING -> Sound.Stopping
    Supervisor.State.CONNECTED -> Sound.Ready
    Supervisor.State.WAIT_ATTACH, Supervisor.State.STARTING, Supervisor.State.AWAIT_ATTACH -> Sound.Starting
    Supervisor.State.BACKOFF -> Sound.Problem(reason(facts))
    Supervisor.State.WAITING -> Sound.Problem(reason(facts.server.block))
}

internal fun reason(block: Block?): Sound.Reason = when (block) {
    Block.NO_WIFI -> Sound.Reason.NO_WIFI
    Block.DEVELOPER_OFF -> Sound.Reason.DEVELOPER_OFF
    Block.OFF -> Sound.Reason.WIRELESS_DEBUGGING_OFF
    Block.SWITCHED_OFF -> Sound.Reason.SWITCHED_OFF
    Block.OTHER_WIFI -> Sound.Reason.OTHER_WIFI
    Block.NOT_HERE -> Sound.Reason.NOT_HERE
    null -> Sound.Reason.NOT_STARTED
}

/** "After a restart of this phone": whether call audio comes back by itself. */
internal enum class Restart { BY_ITSELF, TURNED_OFF, NOT_ALLOWED }

internal fun restart(facts: Facts): Restart = when {
    !facts.secureSettings -> Restart.NOT_ALLOWED
    facts.recovery.allowed -> Restart.BY_ITSELF
    else -> Restart.TURNED_OFF
}

/** The server's side says why in an English sentence; what Android says itself is more exact, so it goes first. */
private fun reason(facts: Facts): Sound.Reason {
    val detail = facts.server.detail
    return when {
        detail.startsWith(ServerSays.NOT_PAIRED) -> Sound.Reason.NOT_PAIRED
        !facts.wifi -> Sound.Reason.NO_WIFI
        facts.wirelessDebugging == false -> Sound.Reason.WIRELESS_DEBUGGING_OFF
        detail.startsWith(ServerSays.NOT_FOUND) -> Sound.Reason.NOT_FOUND
        detail.startsWith(ServerSays.NO_ANSWER) -> Sound.Reason.NO_ANSWER
        else -> Sound.Reason.NOT_STARTED
    }
}

internal fun home(facts: Facts): HomeUi {
    val sound = sound(facts)
    val missing = facts.missingEssential().size
    val over = facts.connections()
    val task = task(facts, sound, missing)
    val phones = facts.phones
    val headline = when {
        !facts.linkEnabled -> Headline.OFF
        facts.link.phase == LinkState.Phase.FAILED -> Headline.FAILED
        facts.link.phase != LinkState.Phase.ON -> Headline.STARTING
        phones is Facts.Phones.Loading -> Headline.LOADING
        phones is Facts.Phones.Unreadable -> Headline.UNREADABLE
        phones is Facts.Phones.Loaded && phones.list.isEmpty() -> Headline.UNPAIRED
        over.isNotEmpty() -> if (task == null && sound == Sound.Ready) Headline.READY else Headline.CONNECTED
        !reachable(facts) -> Headline.UNREACHABLE
        else -> Headline.WAITING
    }
    val line = when (headline) {
        Headline.READY, Headline.CONNECTED -> LineState.CARRIED
        Headline.WAITING, Headline.STARTING -> LineState.SEARCHING
        Headline.LOADING, Headline.UNPAIRED -> LineState.IDLE
        Headline.OFF, Headline.FAILED, Headline.UNREACHABLE, Headline.UNREADABLE -> LineState.BROKEN
    }
    return HomeUi(headline, over, line, task, missing, sound)
}

/** While this phone sleeps: the connection goes on, or it may be held up, or Android lets nothing of it run in the background. */
internal enum class Asleep { RUNS, NOT_ASKED, ASKED, RESTRICTED }

internal fun asleep(facts: Facts): Asleep = when {
    facts.sleep.restricted -> Asleep.RESTRICTED
    else -> when (facts.sleep.battery) {
        BatteryState.EXEMPT -> Asleep.RUNS
        BatteryState.NOT_ASKED -> Asleep.NOT_ASKED
        BatteryState.ASKED -> Asleep.ASKED
    }
}

/** Whether an iPhone has any way to connect. */
internal fun reachable(facts: Facts): Boolean =
    facts.link.bluetooth == LinkState.Bluetooth.READY || facts.link.bluetooth == LinkState.Bluetooth.STARTING || (facts.link.wifi && facts.wifi)

private fun task(facts: Facts, sound: Sound, missing: Int): Task? {
    val phones = facts.phones
    return when {
        !facts.linkEnabled -> Task.TURN_ON
        facts.link.phase == LinkState.Phase.FAILED || facts.link.bluetooth == LinkState.Bluetooth.FAILED -> Task.RESTART_LINK
        facts.link.phase != LinkState.Phase.ON -> null
        facts.link.bluetooth == LinkState.Bluetooth.NO_PERMISSION -> Task.ALLOW_NEARBY
        facts.link.bluetooth == LinkState.Bluetooth.ADAPTER_OFF -> Task.TURN_ON_BLUETOOTH
        phones is Facts.Phones.Unreadable -> Task.READ_PHONES
        phones is Facts.Phones.Loading -> null
        phones is Facts.Phones.Loaded && phones.list.isEmpty() -> Task.PAIR
        asleep(facts) == Asleep.RESTRICTED -> Task.UNRESTRICT
        missing > 0 -> Task.ALLOW_MORE
        asleep(facts) != Asleep.RUNS && !facts.sleep.later -> Task.ALLOW_SLEEP
        sound is Sound.Problem -> Task.FIX_SOUND
        sound == Sound.Off && facts.soundLater -> null
        sound == Sound.Off -> if (facts.adbPaired) Task.TURN_ON_SOUND else Task.SET_UP_SOUND
        else -> null
    }
}

// --- The whole setup

internal enum class SetupStep { PERMISSIONS, LINK, PAIR, SOUND }

internal data class SetupUi(val done: Set<SetupStep>, val steps: List<SetupStep> = SetupStep.entries) {
    val current: SetupStep? = steps.firstOrNull { it !in done }
}

internal fun setup(facts: Facts): SetupUi = SetupUi(
    buildSet {
        if (facts.missingEssential().isEmpty()) add(SetupStep.PERMISSIONS)
        if (facts.linkEnabled && facts.link.phase == LinkState.Phase.ON) add(SetupStep.LINK)
        if ((facts.phones as? Facts.Phones.Loaded)?.list?.isNotEmpty() == true) add(SetupStep.PAIR)
        if (sound(facts) == Sound.Ready) add(SetupStep.SOUND)
    },
    if (facts.versions.helper) SetupStep.entries else SetupStep.entries - SetupStep.SOUND,
)

/** Nothing has been done yet: the welcome page comes first. */
internal fun isFirstStart(facts: Facts): Boolean =
    !facts.linkEnabled && !facts.server.wanted && facts.phones == Facts.Phones.Loaded(emptyList()) && facts.permissions.none { it.value.state == PermissionStep.State.GRANTED && it.key in ESSENTIAL && it.key.permissions(facts.versions).isNotEmpty() }

// --- Call audio, step by step

internal enum class SoundStep { WIFI, NOTIFICATIONS, DEVELOPER, WIRELESS, PAIR, START }

internal data class SoundGuideUi(val done: Set<SoundStep>, val current: SoundStep?, val pairing: Pairing)

/** How far "Pair device with pairing code" is. */
internal enum class Pairing { IDLE, WAITING_FOR_DIALOG, ENTER_CODE, WRONG_CODE, DIALOG_CLOSED, BUSY, DONE, NOT_FINISHED, NO_WIRELESS_DEBUGGING, NOT_PAIRED, NOT_ALLOWED, FAILED }

internal fun pairing(setup: AdbSetupState.Snapshot): Pairing {
    val m = setup.message
    return when (setup.phase) {
        AdbSetupState.Phase.IDLE -> Pairing.IDLE
        AdbSetupState.Phase.DONE -> Pairing.DONE
        AdbSetupState.Phase.WORKING -> when {
            m.startsWith(SetupSays.WAITING) -> Pairing.WAITING_FOR_DIALOG
            m.startsWith(SetupSays.FOUND) -> Pairing.ENTER_CODE
            m.startsWith(SetupSays.WRONG_CODE) || m.startsWith(SetupSays.PAIRING_FAILED) -> Pairing.WRONG_CODE
            m.startsWith(SetupSays.DIALOG_CLOSED) -> Pairing.DIALOG_CLOSED
            else -> Pairing.BUSY
        }
        AdbSetupState.Phase.FAILED -> when {
            m.startsWith(SetupSays.NOT_FINISHED) -> Pairing.NOT_FINISHED
            m.startsWith(SetupSays.NOT_FOUND) -> Pairing.NO_WIRELESS_DEBUGGING
            m.startsWith(SetupSays.NOT_PAIRED) -> Pairing.NOT_PAIRED
            m.startsWith(SetupSays.NOT_ALLOWED) -> Pairing.NOT_ALLOWED
            else -> Pairing.FAILED
        }
    }
}

internal fun soundGuide(facts: Facts): SoundGuideUi {
    val sound = sound(facts)
    val pairing = pairing(facts.setup)
    val forgotten = sound == Sound.Problem(Sound.Reason.NOT_PAIRED) || pairing == Pairing.NOT_PAIRED
    val done = if (sound == Sound.Ready) {
        SoundStep.entries.toSet()
    } else {
        buildSet {
            if (facts.wifi) add(SoundStep.WIFI)
            if (facts.codeNotifications) add(SoundStep.NOTIFICATIONS)
            if (facts.developerOptions == true || facts.wirelessDebugging == true) add(SoundStep.DEVELOPER)
            if (facts.wirelessDebugging == true) add(SoundStep.WIRELESS)
            if (pairing == Pairing.DONE || (facts.adbPaired && !forgotten)) add(SoundStep.PAIR)
        }
    }
    return SoundGuideUi(done, SoundStep.entries.firstOrNull { it !in done }, pairing)
}

/** How the sentences of `Supervisor` and `AdbServerStarter` begin. `MappingTest` checks that they still do. */
internal object ServerSays {
    const val NOT_PAIRED = "adbd does not know this app."
    const val NOT_FOUND = "Wireless debugging was not found."
    const val NO_ANSWER = "The server did not attach."
    val all = listOf(NOT_PAIRED, NOT_FOUND, NO_ANSWER)
}

/** How the sentences of `AdbSetupService` begin. */
internal object SetupSays {
    const val WAITING = "Waiting for the pairing dialog"
    const val FOUND = "Pairing dialog found."
    const val WRONG_CODE = "The code was not accepted."
    const val PAIRING_FAILED = "Pairing failed:"
    const val DIALOG_CLOSED = "The pairing dialog is closed."
    const val NOT_FINISHED = "Pairing was not finished."
    const val NOT_FOUND = "Wireless debugging was not found."
    const val NOT_PAIRED = "adbd does not know this app."
    const val NOT_ALLOWED = "Android did not allow the setup service to start."
    val all = listOf(WAITING, FOUND, WRONG_CODE, PAIRING_FAILED, DIALOG_CLOSED, NOT_FINISHED, NOT_FOUND, NOT_PAIRED, NOT_ALLOWED)
}
