package dev.simbridge.server

import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import java.util.concurrent.ConcurrentHashMap

/** The phone as the shell process can change it. Used from the engine's own thread; the methods may take seconds. */
internal interface ControlDevice {
    val sdk: Int

    /** As Android says it now. Null: it does not. */
    fun read(control: Control): Int?

    /** Ways to change it, the best first. */
    fun ways(control: Control, value: Int): Int

    /** Throws when this way does not exist here; SecurityException when it was refused. */
    fun write(control: Control, way: Int, value: Int)

    /** Rings, is dialled or goes on; also a call of an app. */
    fun inCall(): Boolean

    /** Not one of an app, which may forget to say that it is over. */
    fun phoneCall(): Boolean
    fun emergency(): Boolean

    /** adbd, and with it this process, outlives Wi-Fi. */
    fun usbDebugging(): Boolean
    fun bluetoothOn(): Boolean?
    fun turnBluetoothOn()

    /** The networks that the SIM of a NETWORK_MODE may use. Null: no such SIM, or Android does not say. */
    fun network(control: Control): SimNetwork?

    /** Ways to change them, the best first. */
    val networkWays: Int

    /** Throws as [write]. */
    fun allowNetworks(control: Control, way: Int, subscription: Int, allowed: Long)

    /** The SIM has found a network. Null: Android does not say, or the radio is off. */
    fun inService(control: Control): Boolean?

    /** Null: not set. */
    fun setting(setting: AirSetting): String?
    fun put(setting: AirSetting, value: String?)

    /** Survives this process. Throws when it cannot be written. */
    fun save(record: ControlRecord)

    /** And whether it is of this start of the phone. */
    fun load(): Pair<ControlRecord, Boolean>?

    /** The CPU runs on for so long. */
    fun hold(ms: Long)
}

/**
 * Changes settings of the phone for the iPhone, in the shell process (`controls.md`). [report], [set] and [seen] return at once, because
 * call audio runs over the same connection; [later] runs actions on one thread of its own, in order, where [pause] waits. What can cut
 * the link is taken back when nobody says [seen]. No Android classes.
 */
internal class ControlEngine(
    private val device: ControlDevice,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    /** Runs on in sleep. */
    private val nowMs: () -> Long,
    private val pause: (Long) -> Unit,
) {
    private val working = LinkedHashSet<Control>()
    private val failed = LinkedHashMap<Control, Pair<Reason, Long>>()

    /** The way that worked last. */
    private val worked = HashMap<Control, Int>()

    @Volatile private var record = ControlRecord()

    /** When what the record is about had happened. */
    @Volatile private var airAtMs = 0L
    @Volatile private var wifiAtMs = 0L
    private val netAtMs = ConcurrentHashMap<Control, Long>()

    /** Null: not read yet. */
    private var modes: Map<Control, NetworkMode>? = null
    private var modesAtMs = 0L
    private var reading = false
    private var watching = false

    /** A new version must not take over in the middle of it. */
    val busy: Boolean @Synchronized get() = working.isNotEmpty()

    @Synchronized
    fun report(): ControlReport {
        if (!record.isEmpty) later(0, ::tick) // whoever asks is awake
        return now()
    }

    /** As they were read last, the newest soon. Null: not read yet. */
    @Synchronized
    fun networkModes(): Map<Control, NetworkMode>? {
        if (!reading && (modes == null || nowMs() - modesAtMs >= FRESH_MS)) {
            reading = true
            later(0, ::readModes)
        }
        return modes
    }

    @Synchronized
    fun set(control: Control, value: Int): ControlReport {
        if (control in working) return now()
        failed.remove(control)
        working += control
        later(if (control == Control.RESTART) RESTART_MS else 0) {
            val end = try {
                device.hold(WORK_MS)
                begin(control, value)
            } catch (_: Exception) {
                Reason.FAILED
            }
            if (control != Control.REFRESH_NETWORK || end != null) finish(control, end)
        }
        return now()
    }

    /** An iPhone has asked just now: it is there, also after the change. */
    @Synchronized
    fun seen(): ControlReport {
        val was = record
        val air = was.air
        if (air != null && !air.refresh && proven(Control.AIRPLANE_MODE, airAtMs)) record = record.copy(air = air.copy(untilMs = null))
        if (proven(Control.WIFI, wifiAtMs)) record = record.copy(wifi = null)
        for ((control, net) in was.nets) if (proven(control, netAtMs[control] ?: 0)) record = record.with(control, net.copy(untilMs = null))
        if (record != was) later(0) { runCatching { synchronized(this) { device.save(record) } } }
        return now()
    }

    private fun proven(control: Control, changedMs: Long) = control !in working && nowMs() - changedMs >= SETTLE_MS

    private fun now(): ControlReport {
        val now = nowMs()
        failed.values.removeAll { now - it.second >= REMEMBER_MS }
        fun left(untilMs: Long) = ((untilMs - now + 999) / 1_000).coerceAtLeast(1).toInt()
        val undo = LinkedHashMap<Control, Int>()
        record.air?.let { air -> air.untilMs?.let { if (!air.refresh) undo[Control.AIRPLANE_MODE] = left(it) } }
        record.wifi?.let { undo[Control.WIFI] = left(it.untilMs) }
        for ((control, net) in record.nets) net.untilMs?.let { undo[control] = left(it) }
        return ControlReport(working.toSet(), failed.mapValues { it.value.first }, undo)
    }

    @Synchronized
    private fun finish(control: Control, end: Reason?) {
        working -= control
        if (end != null) failed[control] = end to nowMs()
    }

    @Synchronized
    private fun works(control: Control) = control in working

    // ------------------------------------------------------------ on the engine's own thread

    private fun begin(control: Control, value: Int): Reason? {
        if (device.emergency() || (control in ControlsPort.NOT_IN_CALLS && device.inCall())) return Reason.IN_A_CALL
        return when (control) {
            Control.AIRPLANE_MODE -> when {
                value == 0 -> airplaneOff()
                works(Control.REFRESH_NETWORK) -> Reason.FAILED
                else -> airplaneOn(refresh = false)
            }
            Control.REFRESH_NETWORK -> refresh()
            Control.WIFI -> if (value == 0) wifiOff() else wifiOn()
            Control.RESTART -> restart()
            in ControlsPort.NETWORK_MODES -> networkMode(control, value)
            else -> change(control, value)
        }
    }

    private fun change(control: Control, value: Int): Reason? {
        if (control != Control.MEDIA && device.read(control) == value) return null
        val ways = device.ways(control, value)
        if (ways == 0) return Reason.NOT_ON_THIS_PHONE
        var refused = false
        for (way in (listOfNotNull(worked[control]) + (0 until ways)).distinct()) {
            try {
                device.write(control, way, value)
            } catch (_: SecurityException) {
                refused = true
                continue
            } catch (_: Exception) {
                continue
            }
            if (control == Control.MEDIA || becomes(control, value)) {
                worked[control] = way
                return null
            }
        }
        return if (refused) Reason.NOT_ALLOWED else Reason.FAILED
    }

    private fun becomes(control: Control, value: Int): Boolean {
        for (wait in LOOKS) {
            if (device.read(control) == value) return true
            pause(wait)
        }
        return device.read(control) == value
    }

    private fun airplaneOn(refresh: Boolean): Reason? {
        if (device.read(Control.AIRPLANE_MODE) == 1) return if (refresh) Reason.FAILED else null // the user's own is left as it is
        val bluetooth = device.bluetoothOn() == true
        val wifi = device.read(Control.WIFI) == 1
        val radios = device.setting(AirSetting.RADIOS)
        val settings = LinkedHashMap(record.settings)
        for ((setting, ours) in AirSetting.wanted(radios, device.sdk)) {
            val original = device.setting(setting)
            if (original == ours) continue
            if (!ControlRecord.writable(original) || !ControlRecord.writable(ours)) return Reason.FAILED
            settings[setting] = ControlRecord.Was(original, ours)
        }
        keep(record.copy(settings = settings, air = ControlRecord.Air(nowMs() + UNDO_MS, bluetooth, wifi, refresh))) // before anything is changed
        device.hold(HOLD_MS)
        for ((setting, was) in settings) runCatching { device.put(setting, was.ours) }
        val end = if (device.setting(AirSetting.RADIOS) == AirSetting.narrowed(radios)) change(Control.AIRPLANE_MODE, 1) else Reason.FAILED
        if (end != null) {
            if (device.read(Control.AIRPLANE_MODE) == 0) putBack() else watch()
            return end
        }
        airAtMs = nowMs()
        keep(record.copy(air = record.air?.copy(untilMs = airAtMs + UNDO_MS)))
        keepRadios(bluetooth, wifi)
        airAtMs = nowMs()
        watch()
        return null
    }

    /** What was on before is on again. */
    private fun keepRadios(bluetooth: Boolean, wifi: Boolean) {
        for (look in 1..RADIO_LOOKS) {
            if (bluetooth && device.bluetoothOn() == false) runCatching { device.turnBluetoothOn() }
            if (wifi && device.read(Control.WIFI) == 0) runCatching { change(Control.WIFI, 1) }
            pause(RADIO_MS)
        }
    }

    private fun airplaneOff(): Reason? {
        change(Control.AIRPLANE_MODE, 0)?.let { return it }
        val air = record.air
        putBack()
        if (air != null) keepRadios(air.bluetooth, air.wifi)
        return null
    }

    /** Airplane mode is over. A setting that somebody changed meanwhile is theirs. */
    private fun putBack() {
        val settings = record.settings
        for ((setting, was) in settings) if (device.setting(setting) == was.ours) runCatching { device.put(setting, was.original) }
        // What did not go back is tried again when the server starts the next time.
        keep(record.copy(settings = settings.filter { (setting, was) -> device.setting(setting) == was.ours }, air = null))
    }

    private fun refresh(): Reason? {
        airplaneOn(refresh = true)?.let { return it }
        later(REFRESH_MS) {
            finish(Control.REFRESH_NETWORK, runCatching { airplaneOff() }.getOrDefault(Reason.FAILED)) // if it is still on, the net tries again
        }
        return null
    }

    private fun wifiOff(): Reason? {
        if (!device.usbDebugging()) return Reason.NEEDS_USB_DEBUGGING
        if (device.read(Control.WIFI) == 0) return null
        keep(record.copy(wifi = ControlRecord.Wifi(nowMs() + UNDO_MS)))
        device.hold(HOLD_MS)
        val end = change(Control.WIFI, 0)
        if (end != null) {
            if (device.read(Control.WIFI) == 1) keep(record.copy(wifi = null)) else watch()
            return end
        }
        wifiAtMs = nowMs()
        keep(record.copy(wifi = ControlRecord.Wifi(wifiAtMs + UNDO_MS)))
        watch()
        return null
    }

    private fun wifiOn(): Reason? = change(Control.WIFI, 1).also { if (it == null && record.wifi != null) keep(record.copy(wifi = null)) }

    private fun restart(): Reason {
        for (way in 0 until device.ways(Control.RESTART, 1)) {
            if (runCatching { device.write(Control.RESTART, way, 1) }.isSuccess) pause(RESTARTS_MS)
        }
        return Reason.FAILED // we are still here
    }

    private fun readModes() {
        val read = ControlsPort.NETWORK_MODES.mapNotNull { control ->
            runCatching { device.network(control)?.let(NetworkModes::of) }.getOrNull()?.let { control to it }
        }.toMap()
        synchronized(this) {
            modes = read
            modesAtMs = nowMs()
            reading = false
        }
    }

    private fun networkMode(control: Control, value: Int): Reason? {
        val before = device.network(control) ?: return Reason.NOT_ON_THIS_PHONE
        val wanted = NetworkModes.allowed(value, before) ?: return Reason.NOT_ON_THIS_PHONE
        if (NetworkModes.of(before)?.value == value) return null
        // A second change before the first one is proven: both are taken back together.
        val first = record.nets[control]?.takeIf { it.subscription == before.subscription && it.ours == before.allowed }
        val original = first?.original ?: before.allowed
        val served = first?.served ?: (device.inService(control) == true)
        keep(record.with(control, net(before.subscription, original, wanted, served))) // before anything is changed
        device.hold(HOLD_MS)
        val end = allowNetworks(control, before, wanted, value)
        if (end != null) {
            if (device.network(control)?.allowed != before.allowed) allowNetworks(control, before, before.allowed, null)
            if (device.network(control)?.allowed == before.allowed) keep(record.with(control, first))
            watch()
            return end
        }
        netAtMs[control] = nowMs()
        val ours = device.network(control)?.allowed ?: wanted // Android leaves out what it does not need
        val isOld = NetworkModes.of(before.copy(allowed = original))?.value == value
        keep(record.with(control, if (isOld) null else net(before.subscription, original, ours, served)))
        readModes()
        watch()
        return null
    }

    private fun net(subscription: Int, original: Long, ours: Long, served: Boolean) =
        ControlRecord.Net(subscription, original, ours, nowMs() + UNDO_MS, if (served) nowMs() + SERVICE_MS else null, served)

    /** [value]: the choice that it must read back as; null: exactly [allowed]. */
    private fun allowNetworks(control: Control, sim: SimNetwork, allowed: Long, value: Int?): Reason? {
        fun done(): Boolean {
            val now = device.network(control) ?: return false
            return now.subscription == sim.subscription && (now.allowed == allowed || (value != null && NetworkModes.of(now)?.value == value))
        }
        var refused = false
        for (way in (listOfNotNull(worked[control]) + (0 until device.networkWays)).distinct()) {
            try {
                device.allowNetworks(control, way, sim.subscription, allowed)
            } catch (_: SecurityException) {
                refused = true
                continue
            } catch (_: Exception) {
                continue
            }
            if (LOOKS.any { wait -> done().also { if (!it) pause(wait) } } || done()) {
                worked[control] = way
                return null
            }
        }
        return if (refused) Reason.NOT_ALLOWED else Reason.FAILED
    }

    // ------------------------------------------------------------ the net

    private fun watch() {
        if (watching) return
        watching = true
        later(WATCH_MS) {
            watching = false
            tick()
        }
    }

    /** What is overdue, and what somebody ended on the phone. */
    private fun tick() {
        val air = record.air
        if (air != null && !works(Control.AIRPLANE_MODE) && !works(Control.REFRESH_NETWORK)) runCatching {
            val over = air.untilMs != null && nowMs() >= air.untilMs && !device.phoneCall()
            if (device.read(Control.AIRPLANE_MODE) == 0) {
                putBack()
            } else if (over && airplaneOff() == null && !air.refresh) {
                undone(Control.AIRPLANE_MODE)
            }
        }
        val wifi = record.wifi
        if (wifi != null && !works(Control.WIFI)) runCatching {
            if (device.read(Control.WIFI) == 1) {
                keep(record.copy(wifi = null))
            } else if (nowMs() >= wifi.untilMs && !device.phoneCall() && wifiOn() == null) {
                undone(Control.WIFI)
            }
        }
        for ((control, net) in record.nets) if (!works(control)) runCatching { tick(control, net) }
        if (record.air != null || record.wifi != null || record.nets.isNotEmpty()) {
            if (record.wifi != null || record.air?.untilMs != null || record.nets.isNotEmpty()) device.hold(2 * WATCH_MS)
            watch()
        }
    }

    private fun tick(control: Control, net: ControlRecord.Net) {
        val now = device.network(control) ?: return
        if (now.subscription != net.subscription || now.allowed != net.ours) { // another SIM, or somebody's own choice
            keep(record.with(control, null))
            return
        }
        if (net.serviceMs != null) {
            val serves = device.inService(control)
            // At first the radio may still say what it had before. With the radio off it cannot be told, and then it does not count.
            if ((serves == true && nowMs() >= net.serviceMs - SERVICE_MS + SERVICE_SETTLE_MS) || (serves == null && nowMs() >= net.serviceMs)) {
                keep(record.with(control, net.copy(serviceMs = null)))
                return
            }
        }
        val alone = net.untilMs != null && nowMs() >= net.untilMs
        val silent = net.serviceMs != null && nowMs() >= net.serviceMs
        if ((!alone && !silent) || device.phoneCall() || allowNetworks(control, now, net.original, null) != null) return
        keep(record.with(control, null))
        readModes()
        undone(control, if (alone) Reason.UNDONE else Reason.NO_SERVICE)
    }

    @Synchronized
    private fun undone(control: Control, why: Reason = Reason.UNDONE) {
        failed[control] = why to nowMs()
    }

    @Synchronized
    private fun keep(next: ControlRecord) {
        device.save(next)
        record = next
    }

    /** Once, when the process starts: what an earlier one, or the last start of the phone, left. */
    fun recover() = later(0) {
        val (left, sameBoot) = device.load() ?: return@later
        val now = nowMs()
        fun due(untilMs: Long) = if (sameBoot) minOf(untilMs, now + UNDO_MS) else now
        synchronized(this) {
            record = left.copy(
                air = left.air?.let { air -> air.copy(untilMs = if (air.refresh) now else air.untilMs?.let(::due)) },
                wifi = left.wifi?.let { ControlRecord.Wifi(due(it.untilMs)) },
                // After a restart the SIM looks for its network from the beginning.
                nets = left.nets.mapValues { (_, net) -> net.copy(untilMs = net.untilMs?.let(::due), serviceMs = net.serviceMs?.let { now + SERVICE_MS }) },
            )
        }
        if (record.air == null && device.read(Control.AIRPLANE_MODE) == 0) putBack()
        tick()
    }

    /** The server ends and nobody follows it: nothing of ours stays. Waits. */
    fun end() {
        if (record.isEmpty) device.load()?.let { record = it.first }
        if (record.air != null) runCatching { airplaneOff() }
        if (record.wifi != null) runCatching { wifiOn() }
        for ((control, net) in record.nets) runCatching {
            val now = device.network(control)
            if (now?.subscription == net.subscription && now.allowed == net.ours) allowNetworks(control, now, net.original, null)
            keep(record.with(control, null))
        }
    }

    companion object {
        const val UNDO_MS = 60_000L
        const val SETTLE_MS = 5_000L
        const val REFRESH_MS = 5_000L
        const val RESTART_MS = 1_500L
        const val RESTARTS_MS = 15_000L
        const val WATCH_MS = 5_000L
        const val REMEMBER_MS = 60_000L
        const val RADIO_MS = 500L
        const val RADIO_LOOKS = 8

        /** The SIM must have found a network again by then. */
        const val SERVICE_MS = 120_000L
        const val SERVICE_SETTLE_MS = 15_000L
        const val FRESH_MS = 2_000L
        private const val WORK_MS = 45_000L
        private const val HOLD_MS = 75_000L

        /** 3 s in all. */
        private val LOOKS = listOf(100L, 200L, 400L, 800L, 1_500L)
    }
}
