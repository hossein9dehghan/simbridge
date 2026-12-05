package dev.simbridge.server

import dev.simbridge.protocol.v1.ControlItem.Control

/** Android's own commands for the controls, the best first. Constants and numbers only: nothing that came from an iPhone is text in them. */
internal object ControlCommands {
    fun of(control: Control, value: Int): List<List<String>> {
        val on = value != 0
        return when (control) {
            Control.AIRPLANE_MODE -> listOf(cmd("connectivity", "airplane-mode", if (on) "enable" else "disable"))
            Control.MOBILE_DATA -> listOf(cmd("phone", "data", if (on) "enable" else "disable"), svc("data", if (on) "enable" else "disable"))
            Control.WIFI -> listOf(cmd("wifi", "set-wifi-enabled", if (on) "enabled" else "disabled"), svc("wifi", if (on) "enable" else "disable"))
            Control.DO_NOT_DISTURB -> listOf(cmd("notification", "set_dnd", if (on) "priority" else "off"))
            Control.SOUND_MODE -> listOfNotNull(RINGER.getOrNull(value)?.let { cmd("audio", "set-ringer-mode", it) })
            Control.RING_VOLUME -> listOf(cmd("media_session", "volume", "--stream", "2", "--set", value.toString()))
            Control.BATTERY_SAVER -> listOf(cmd("power", "set-mode", if (on) "1" else "0"), put("global", "low_power", if (on) "1" else "0"))
            Control.LOCATION -> listOf(cmd("location", "set-location-enabled", on.toString()), put("secure", "location_mode", if (on) "3" else "0"))
            Control.MEDIA -> when (value) {
                1 -> listOf(cmd("media_session", "dispatch", "play-pause"), input("85"))
                2 -> listOf(cmd("media_session", "dispatch", "next"), input("87"))
                3 -> listOf(cmd("media_session", "dispatch", "previous"), input("88"))
                else -> emptyList()
            }
            Control.RESTART -> listOf(svc("power", "reboot"), listOf("/system/bin/reboot"))
            else -> emptyList() // only as methods of Android
        }
    }

    val BLUETOOTH_ON = listOf(cmd("bluetooth_manager", "enable"), svc("bluetooth", "enable"))

    /** As bits, in the binary notation of this command. */
    fun allowNetworks(slot: Int, allowed: Long) = cmd("phone", "set-allowed-network-types-for-users", "-s", slot.toString(), allowed.toString(2))

    fun get(table: String, key: String) = cmd("settings", "get", table, key)
    fun put(table: String, key: String, value: String) = cmd("settings", "put", table, key, value)
    fun delete(table: String, key: String) = cmd("settings", "delete", table, key)

    /** What `dumpsys bluetooth_manager` says. Null: nothing that is understood. */
    fun bluetoothOn(dump: String): Boolean? = when (STATE.find(dump)?.groupValues?.get(1)) {
        "ON" -> true
        null -> ENABLED.find(dump)?.groupValues?.get(1)?.toBoolean()
        else -> false // also BLE_ON and TURNING_OFF
    }

    private fun cmd(vararg words: String) = listOf("/system/bin/cmd", *words)
    private fun svc(vararg words: String) = listOf("/system/bin/svc", *words)
    private fun input(key: String) = listOf("/system/bin/input", "keyevent", key)

    private val RINGER = listOf("SILENT", "VIBRATE", "NORMAL")
    private val STATE = Regex("^\\s*state: (\\w+)\\s*$", RegexOption.MULTILINE)
    private val ENABLED = Regex("^\\s*enabled: (true|false)\\s*$", RegexOption.MULTILINE)
}
