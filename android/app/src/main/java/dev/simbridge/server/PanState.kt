package dev.simbridge.server

/**
 * Whether the phone shares over Bluetooth, from what Android tells. Nothing says it in one place on all versions: Bluetooth's own report
 * ([dump]), the interface that comes with the first device, and the answer to what was asked for. No Android classes.
 */
internal class PanState(private val bluetoothOn: (dump: String) -> Boolean?) {
    /** TetheringManager's own answer, which it gives after it has looked. Null: not asked. */
    @Volatile var told: Boolean? = null

    /** A device is connected over it. */
    @Volatile var shared = false

    /** This phone's report is understood: it said "on" once. */
    private var understood = false

    fun read(dump: String?): ShareDevice.Ap {
        if (dump != null && bluetoothOn(dump) == false) {
            told = null
            shared = false
            return ShareDevice.Ap.OFF
        }
        val says = dump?.let { SHARING.find(it) }?.groupValues?.get(1)?.toBoolean()
        if (says == true) understood = true
        val on = when {
            shared || says == true -> true
            says == false && understood -> false
            else -> told == true
        }
        return if (on) ShareDevice.Ap.ON else ShareDevice.Ap.OFF
    }

    private companion object {
        /** PanService in `dumpsys bluetooth_manager`. */
        val SHARING = Regex("^\\s*m?(?:Is)?Tether(?:ing)?On: (true|false)\\s*$", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
    }
}
