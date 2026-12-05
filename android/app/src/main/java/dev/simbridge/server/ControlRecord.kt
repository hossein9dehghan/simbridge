package dev.simbridge.server

import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem.Control

/** Settings of Android that decide what airplane mode switches off. All but the first are of Android 13: what stays on by the user's choice. */
internal enum class AirSetting(val table: String, val key: String) {
    RADIOS("global", "airplane_mode_radios"),
    APM("global", "apm_enhancement_enabled"),
    APM_BLUETOOTH("secure", "bluetooth_apm_state"),
    APM_BLUETOOTH_USED("secure", "apm_user_toggled_bluetooth"),
    APM_WIFI("secure", "wifi_apm_state"),
    APM_WIFI_USED("secure", "apm_user_toggled_wifi"),
    ;

    companion object {
        /** Without Bluetooth and Wi-Fi. */
        fun narrowed(radios: String?): String = radios.orEmpty().split(',').filter { it.isNotBlank() && it != "bluetooth" && it != "wifi" }.joinToString(",").ifEmpty { "cell" }

        /** What each of them must be for an airplane mode that leaves Bluetooth and Wi-Fi alone. */
        fun wanted(radios: String?, sdk: Int): Map<AirSetting, String> =
            mapOf(RADIOS to narrowed(radios)) + if (sdk < 33) emptyMap() else entries.filter { it != RADIOS }.associateWith { "1" }
    }
}

/**
 * What [ControlEngine] has to take back, on disk, for the case that its process dies or the phone restarts. Names of settings and their
 * values only. No Android classes.
 */
internal data class ControlRecord(val settings: Map<AirSetting, Was> = emptyMap(), val air: Air? = null, val wifi: Wifi? = null, val nets: Map<Control, Net> = emptyMap()) {
    /** [original] null: it was not set. */
    data class Was(val original: String?, val ours: String)

    /** [untilMs]: when it is taken back, null = an iPhone was there since. The clock runs on in sleep, within one start of the phone. */
    data class Air(val untilMs: Long?, val bluetooth: Boolean, val wifi: Boolean, val refresh: Boolean)
    data class Wifi(val untilMs: Long)

    /**
     * The networks of one SIM, as Android's bits. [untilMs] as above. [serviceMs]: a network must be found by then, null = there was one since, or
     * none before. [served]: there was one before.
     */
    data class Net(val subscription: Int, val original: Long, val ours: Long, val untilMs: Long?, val serviceMs: Long?, val served: Boolean)

    val isEmpty get() = settings.isEmpty() && air == null && wifi == null && nets.isEmpty()

    /** [net] null, or with nothing left to prove: forgotten. */
    fun with(control: Control, net: Net?) = copy(nets = if (net == null || (net.untilMs == null && net.serviceMs == null)) nets - control else nets + (control to net))

    fun encode(boot: String): String = buildString {
        append("$HEADER $boot\n")
        for ((s, w) in settings) append("set ${s.name} ${w.original?.let { "=$it" } ?: "-"} ${w.ours}\n")
        air?.let { append("air ${it.untilMs ?: "-"} ${it.bluetooth} ${it.wifi} ${it.refresh}\n") }
        wifi?.let { append("wifi ${it.untilMs}\n") }
        for ((c, n) in nets) append("net ${c.name} ${n.subscription} ${n.original} ${n.ours} ${n.untilMs ?: "-"} ${n.serviceMs ?: "-"} ${n.served}\n")
    }

    companion object {
        private const val HEADER = "simbridge-controls-1"

        /** With the boot it was written in. Null: nothing usable. A line that was cut off counts for nothing. */
        fun decode(text: String): Pair<ControlRecord, String>? {
            val lines = text.substringBeforeLast('\n', "").lines()
            val head = lines.firstOrNull()?.split(' ') ?: return null
            if (head.size != 2 || head[0] != HEADER) return null
            val settings = LinkedHashMap<AirSetting, Was>()
            var air: Air? = null
            var wifi: Wifi? = null
            val nets = LinkedHashMap<Control, Net>()
            for (line in lines.drop(1)) {
                val p = line.split(' ')
                when {
                    p[0] == "set" && p.size == 4 -> AirSetting.entries.firstOrNull { it.name == p[1] }?.let {
                        settings[it] = Was(if (p[2].startsWith("=")) p[2].drop(1) else null, p[3])
                    }
                    p[0] == "air" && p.size == 5 -> air = Air(p[1].toLongOrNull(), p[2] == "true", p[3] == "true", p[4] == "true")
                    p[0] == "wifi" && p.size == 2 -> wifi = p[1].toLongOrNull()?.let(::Wifi)
                    p[0] == "net" && p.size == 8 -> {
                        val control = ControlsPort.NETWORK_MODES.firstOrNull { it.name == p[1] } ?: continue
                        val subscription = p[2].toIntOrNull() ?: continue
                        val original = p[3].toLongOrNull() ?: continue
                        val ours = p[4].toLongOrNull() ?: continue
                        nets[control] = Net(subscription, original, ours, p[5].toLongOrNull(), p[6].toLongOrNull(), p[7] == "true")
                    }
                }
            }
            return ControlRecord(settings, air, wifi, nets) to head[1]
        }

        /** Android's own values are short words with commas. Anything else could not be put back as it was. */
        fun writable(value: String?) = value == null || PLAIN.matches(value)

        private val PLAIN = Regex("[A-Za-z0-9_,.-]{0,200}")
    }
}
