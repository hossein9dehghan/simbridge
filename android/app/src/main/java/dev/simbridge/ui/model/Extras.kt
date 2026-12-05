package dev.simbridge.ui.model

import dev.simbridge.R
import dev.simbridge.controls.ControlCenter
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.link.files.FileTransfer
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.FileState

/** What the pages about files, rules, notifications and privacy know. No Android types but resource numbers. */
internal data class Extras(
    val acceptAll: Boolean = false,
    val screening: SimBridgeLink.Screening = SimBridgeLink.Screening.NOT_ALLOWED,
    val exactAlarms: Boolean = true,
    val mirror: Mirror = Mirror(),
    val privacy: Privacy = Privacy(),
    val controls: Controls = Controls(),
    val rows: Rows = Rows(),
)

/** What the iPhone may read and delete here. Wanted without allowed: Android's permission is missing. [helper]: the shell server is there. */
internal data class Rows(
    val messages: Boolean = false, val messagesAllowed: Boolean = false, val calls: Boolean = false, val callsAllowed: Boolean = false, val helper: Boolean = true,
)

/** [apps] null: not read yet. */
internal data class Mirror(val on: Boolean = false, val allowed: Boolean = false, val apps: List<App>? = null) {
    data class App(val id: String, val name: String, val chosen: Boolean, val codes: Boolean)
}

/**
 * Bytes. [bluetooth] and [local]: between this phone and paired iPhones since [sinceMs], counted by SimBridge. [all]: everything that Android counted on
 * SimBridge's network sockets since then. [mobile]: Android's count over mobile data, of 30 days. Null: Android does not say.
 */
internal data class Privacy(val sinceMs: Long = 0, val bluetooth: Long = 0, val local: Long = 0, val all: Long? = null, val mobile: Long? = null) {
    /** What Android counted beyond the iPhones' own bytes: headers of the local network, and the helper's connection within this phone. */
    val rest: Long? get() = all?.let { maxOf(0, it - local) }
}

/** What the iPhone may change here. [helper]: the shell server is there. [last]: changed by an iPhone since SimBridge runs; kept nowhere. */
internal data class Controls(val on: Boolean = false, val helper: Boolean = true, val last: Last? = null) {
    /** [name] and [word] are resource numbers. */
    data class Last(val name: Int, val word: Int?, val atMs: Long)
}

internal object ControlsUi {
    enum class Group(val title: Int, val text: Int) {
        NETWORK(R.string.controls_network, R.string.controls_network_text),
        WIFI(R.string.controls_wifi, R.string.controls_wifi_text),
        SOUND(R.string.controls_sound, R.string.controls_sound_text),
        PHONE(R.string.controls_phone, R.string.controls_phone_text),
        RESTART(R.string.controls_restart, R.string.controls_restart_text),
    }

    val groups = Group.entries

    fun last(last: ControlCenter.Last?): Controls.Last? {
        val name = name(last?.control ?: return null) ?: return null
        val word = when (last.control) {
            Control.SOUND_MODE -> listOf(R.string.control_silent, R.string.control_vibrate, R.string.control_sound).getOrNull(last.value)
            in WITHOUT_WORD -> null
            in ControlsPort.NETWORK_MODES -> listOf(R.string.control_2g, R.string.control_3g, R.string.control_4g, R.string.control_5g).getOrNull(last.value - 2)
            else -> if (last.value == 0) R.string.control_off else R.string.control_on
        }
        return Controls.Last(name, word, last.atMs)
    }

    private val WITHOUT_WORD = setOf(Control.REFRESH_NETWORK, Control.DATA_SIM, Control.RING_VOLUME, Control.SCREEN, Control.MEDIA, Control.RESTART)

    private fun name(control: Control): Int? = when (control) {
        Control.AIRPLANE_MODE -> R.string.control_airplane
        Control.REFRESH_NETWORK -> R.string.control_refresh
        Control.MOBILE_DATA -> R.string.control_data
        Control.DATA_SIM -> R.string.control_data_sim
        Control.DATA_ROAMING -> R.string.control_roaming
        Control.WIFI -> R.string.control_wifi
        Control.DO_NOT_DISTURB -> R.string.control_dnd
        Control.SOUND_MODE -> R.string.control_sound_mode
        Control.RING_VOLUME -> R.string.control_volume
        Control.FLASHLIGHT -> R.string.control_flashlight
        Control.BATTERY_SAVER -> R.string.control_battery
        Control.LOCATION -> R.string.control_location
        Control.SCREEN -> R.string.control_screen
        Control.MEDIA -> R.string.control_media
        Control.RESTART -> R.string.control_restart
        in ControlsPort.NETWORK_MODES -> R.string.control_network_mode
        else -> null
    }
}

internal object FilesUi {
    fun asking(files: List<FileTransfer>) = files.filter { it.incoming && it.state == FileState.State.ASKING }
    fun open(files: List<FileTransfer>) = files.filter { !it.over && !(it.incoming && it.state == FileState.State.ASKING) }
    fun over(files: List<FileTransfer>) = files.filter { it.over }

    /** 0 to 100, null when there is nothing to show. */
    fun percent(file: FileTransfer): Int? =
        if (file.state == FileState.State.RUNNING && file.size > 0) (file.moved * 100 / file.size).toInt().coerceIn(0, 100) else null

    fun word(file: FileTransfer): Int = when (file.state) {
        FileState.State.ASKING -> if (file.incoming) dev.simbridge.R.string.files_asking else dev.simbridge.R.string.files_waiting
        FileState.State.WAITING_FOR_WIFI -> dev.simbridge.R.string.files_waiting_wifi
        FileState.State.RUNNING -> if (file.incoming) dev.simbridge.R.string.files_receiving else dev.simbridge.R.string.files_sending
        FileState.State.DONE -> if (file.incoming) dev.simbridge.R.string.files_received else dev.simbridge.R.string.files_sent
        FileState.State.REFUSED -> if (file.incoming) dev.simbridge.R.string.files_refused_here else dev.simbridge.R.string.files_refused
        FileState.State.CANCELLED -> dev.simbridge.R.string.files_cancelled
        FileState.State.EXPIRED -> dev.simbridge.R.string.files_expired
        else -> when (file.failure) {
            FileState.Failure.TOO_LARGE -> dev.simbridge.R.string.files_too_large
            FileState.Failure.NO_SPACE -> dev.simbridge.R.string.files_no_space
            FileState.Failure.DAMAGED -> dev.simbridge.R.string.files_damaged
            FileState.Failure.SOURCE_GONE -> dev.simbridge.R.string.files_gone
            FileState.Failure.TOO_MANY -> dev.simbridge.R.string.files_too_many
            else -> dev.simbridge.R.string.files_failed
        }
    }
}
