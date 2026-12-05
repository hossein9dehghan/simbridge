package dev.simbridge.ui

import dev.simbridge.R
import dev.simbridge.checkup.Versions
import dev.simbridge.link.LinkState
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.server.ServerLink
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.Sound
import dev.simbridge.ui.model.sound

/** One sentence about call audio. */
internal fun soundText(sound: Sound): Int = when (sound) {
    Sound.Off -> R.string.sound_off_text
    Sound.Starting -> R.string.sound_starting_text
    Sound.Ready -> R.string.sound_ready_text
    Sound.Stopping -> R.string.sound_stopping_text
    Sound.NotThere -> R.string.sound_not_there_text
    is Sound.Problem -> when (sound.reason) {
        Sound.Reason.NO_WIFI -> R.string.sound_no_wifi
        Sound.Reason.DEVELOPER_OFF -> R.string.sound_developer_off
        Sound.Reason.WIRELESS_DEBUGGING_OFF -> R.string.sound_wireless_off
        Sound.Reason.SWITCHED_OFF -> R.string.sound_switched_off
        Sound.Reason.OTHER_WIFI -> R.string.sound_other_wifi
        Sound.Reason.NOT_HERE -> R.string.sound_not_here
        Sound.Reason.NOT_FOUND -> R.string.sound_not_found
        Sound.Reason.NOT_PAIRED -> R.string.sound_not_paired
        Sound.Reason.NO_ANSWER -> R.string.sound_no_answer
        Sound.Reason.NOT_STARTED -> R.string.sound_not_started
    }
}

/** The same for the notification, which knows only what the helper's side says. */
internal fun soundNotice(s: ServerLink.Snapshot): Int =
    soundText(sound(Facts(server = Facts.Server(true, s.state, s.detail, block = s.block), wifi = true)))

/** Which fixed text stands for which state. No text here takes user data. */
internal object LinkTexts {
    fun link(enabled: Boolean, phase: LinkState.Phase): Int = when {
        !enabled -> R.string.link_off
        phase == LinkState.Phase.ON -> R.string.link_on
        phase == LinkState.Phase.FAILED -> R.string.link_failed
        else -> R.string.link_starting
    }

    fun bluetooth(state: LinkState.Bluetooth): Int = when (state) {
        LinkState.Bluetooth.OFF -> R.string.bluetooth_off
        LinkState.Bluetooth.UNAVAILABLE -> R.string.bluetooth_unavailable
        LinkState.Bluetooth.NO_PERMISSION -> R.string.bluetooth_no_permission
        LinkState.Bluetooth.ADAPTER_OFF -> R.string.bluetooth_adapter_off
        LinkState.Bluetooth.STARTING -> R.string.bluetooth_starting
        LinkState.Bluetooth.READY -> R.string.bluetooth_ready
        LinkState.Bluetooth.FAILED -> R.string.bluetooth_failed
    }

    /** [server]: the shell server, which alone can allow it. */
    fun callControl(allowed: Boolean, server: Supervisor.State, versions: Versions = Versions()): Int = when {
        allowed -> R.string.call_control_on
        !versions.callControl -> R.string.call_control_not_there
        server == Supervisor.State.CONNECTED -> R.string.call_control_off
        else -> R.string.call_control_no_server
    }

    fun wifi(listening: Boolean): Int = if (listening) R.string.wifi_ready else R.string.wifi_off

    fun connection(kinds: Set<TransportKind>): Int = when {
        TransportKind.TCP in kinds && TransportKind.GATT in kinds -> R.string.connected_both
        TransportKind.TCP in kinds -> R.string.connected_wifi
        TransportKind.GATT in kinds -> R.string.connected_bluetooth
        else -> R.string.not_connected
    }
}
