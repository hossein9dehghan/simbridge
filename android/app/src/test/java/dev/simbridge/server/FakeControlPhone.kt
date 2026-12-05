package dev.simbridge.server

import dev.simbridge.protocol.v1.ControlItem.Control
import java.io.IOException

/** An invented phone that keeps to Android's rules of airplane mode. Time passes only when it is told to. */
internal class FakeControlPhone(override var sdk: Int = 34) : ControlDevice {
    class Due(val at: Long, val action: () -> Unit)

    var now = 10_000_000L
    val due = ArrayList<Due>()

    /** Of the process: gone with it. */
    fun later(delayMs: Long, action: () -> Unit) {
        due += Due(now + delayMs, action)
    }

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = due.filter { it.at <= end }.minByOrNull { it.at } ?: break
            due.remove(next)
            now = maxOf(now, next.at)
            next.action()
        }
        now = maxOf(now, end)
    }

    val values = HashMap(
        mapOf(
            Control.AIRPLANE_MODE to 0, Control.MOBILE_DATA to 1, Control.DATA_SIM to 1, Control.DATA_ROAMING to 0, Control.WIFI to 1, Control.DO_NOT_DISTURB to 0,
            Control.SOUND_MODE to 2, Control.RING_VOLUME to 5, Control.BATTERY_SAVER to 0, Control.LOCATION to 1, Control.SCREEN to 1,
        ),
    )
    val settings = HashMap<AirSetting, String>(mapOf(AirSetting.RADIOS to RADIOS))
    var bluetooth = true
    var call = false
    var emergencyCall = false
    var usb = true

    /** Android 12 and 13: what airplane mode switches off was decided when the phone started. */
    var dropsBluetooth = false

    /** Commands that are not there, refused, or do nothing, as control and way. */
    val missing = HashSet<Pair<Control, Int>>()
    val refused = HashSet<Pair<Control, Int>>()
    val idle = HashSet<Pair<Control, Int>>()
    val wrote = ArrayList<Triple<Control, Int, Int>>()
    var holdUntil = 0L

    /** The setting cannot be written. */
    var stuck: AirSetting? = null
    var diskFull = false
    var file: ControlRecord? = null
    var boot = 1
    private var fileBoot = 1

    override fun read(control: Control) = values[control]

    override fun ways(control: Control, value: Int) = when (control) {
        Control.AIRPLANE_MODE, Control.WIFI, Control.MOBILE_DATA, Control.DATA_SIM, Control.MEDIA, Control.RESTART, Control.SOUND_MODE -> 2
        Control.FLASHLIGHT -> 0
        else -> 1
    }

    override fun write(control: Control, way: Int, value: Int) {
        wrote += Triple(control, way, value)
        if (control to way in missing) throw IOException("cmd")
        if (control to way in refused) throw SecurityException("cmd")
        if (control to way in idle) return
        if (control in values) values[control] = value
        if (control == Control.AIRPLANE_MODE) {
            val on = value == 1
            if (on && sensitive("wifi")) values[Control.WIFI] = 0
            if (on && (sensitive("bluetooth") || dropsBluetooth)) bluetooth = false
        }
    }

    private fun sensitive(radio: String) = radio in settings[AirSetting.RADIOS].orEmpty().split(',')

    /** An app has one. */
    var appCall = false
    override fun inCall() = call || appCall
    override fun phoneCall() = call
    override fun emergency() = emergencyCall
    override fun usbDebugging() = usb
    override fun bluetoothOn(): Boolean? = bluetooth
    override fun turnBluetoothOn() {
        bluetooth = true
    }

    /** By control: what the SIM may use. */
    val networks = HashMap(mapOf(Control.NETWORK_MODE_1 to SimNetwork(1, ALL_NETWORKS, ALL_NETWORKS)))

    /** Android says no such thing. */
    val missingNetworks = HashSet<Int>()
    val idleNetworks = HashSet<Int>()
    val refusedNetworks = HashSet<Int>()
    val allowedNetworks = ArrayList<Triple<Control, Int, Long>>()

    /** Null: the radio is off. */
    var service: Boolean? = true
    override val networkWays = 2
    override fun network(control: Control) = networks[control]
    override fun inService(control: Control) = service

    override fun allowNetworks(control: Control, way: Int, subscription: Int, allowed: Long) {
        check(file?.nets?.containsKey(control) == true) { "changed before it was noted" }
        allowedNetworks += Triple(control, way, allowed)
        if (way in missingNetworks) throw NoSuchMethodException("setAllowedNetworkTypesForReason")
        if (way in refusedNetworks) throw SecurityException("setAllowedNetworkTypesForReason")
        if (way in idleNetworks) return
        networks[control] = networks.getValue(control).copy(allowed = allowed and LTE_CA.inv()) // as Android keeps it
    }

    override fun setting(setting: AirSetting) = settings[setting]

    override fun put(setting: AirSetting, value: String?) {
        if (setting == stuck) return
        check(file != null) { "changed before it was noted" }
        if (value == null) settings.remove(setting) else settings[setting] = value
        // Android 14: it looks at once.
        if (setting == AirSetting.RADIOS && values[Control.AIRPLANE_MODE] == 1 && sensitive("bluetooth")) bluetooth = false
    }

    override fun save(record: ControlRecord) {
        if (diskFull) throw IOException("full")
        fileBoot = boot
        file = record.takeUnless { it.isEmpty }?.let { ControlRecord.decode(it.encode("b"))!!.first }
    }

    override fun load() = file?.let { it to (fileBoot == boot) }

    override fun hold(ms: Long) {
        holdUntil = maxOf(holdUntil, now + ms)
    }

    fun engine() = ControlEngine(this, ::later, { now }) { now += it }

    companion object {
        const val RADIOS = "cell,bluetooth,uwb,wifi,wimax"
        const val NARROW = "cell,uwb,wimax"
        const val GSM = 0x8003L
        const val WCDMA = 0x4384L
        const val LTE = 0x1000L
        const val LTE_CA = 0x40000L
        const val NR = 0x80000L
        const val IWLAN = 0x20000L
        const val ALL_NETWORKS = GSM or WCDMA or LTE or NR or IWLAN
    }
}
