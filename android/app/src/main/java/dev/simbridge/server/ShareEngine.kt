package dev.simbridge.server

import dev.simbridge.server.ShareReport.Failure
import dev.simbridge.server.ShareReport.State

/** One way to share, the Wi-Fi hotspot or Bluetooth, as the shell process can reach it. The methods may take a moment; none of them waits for Wi-Fi. */
internal interface ShareDevice {
    enum class Ap { UNKNOWN, OFF, STARTING, ON, STOPPING }

    fun ap(): Ap

    /** Null: Android does not say. */
    fun supported(): Boolean?
    fun network(): ShareNetwork?
    fun clients(): Int?
    fun frequencyMhz(): Int

    /** Ways to switch it, the best first. */
    val ways: Int

    /** [result] gets TetheringManager's number, 0 for success, on any thread. Throws when this way does not exist here. */
    fun start(way: Int, ui: Boolean, result: (Int) -> Unit)

    /** Throws when this way does not exist here. */
    fun stop(way: Int)
}

/** What [ShareEngine] needs to take something back when no iPhone is there after it. */
internal interface ShareNet {
    /** Survives this process, not a restart of the phone: sharing does not either. Null: nothing to take back. */
    fun save(untilMs: Long?)
    fun load(): Long?

    /** The CPU runs on for so long. */
    fun hold(ms: Long)

    /** It is not taken back while one goes on. */
    fun phoneCall(): Boolean
}

/**
 * Internet sharing in the shell process. All methods return at once, because call audio runs over the same connection;
 * [later] runs actions on one thread of its own, in order. Never changes the hotspot's settings, and the switch only when asked.
 * It stays on when the app, this process or the connection ends. No Android classes.
 */
internal class ShareEngine(
    private val device: ShareDevice,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    /** With a [net], it runs on in sleep. */
    private val nowMs: () -> Long,
    private val net: ShareNet? = null,
    private val explain: (Int) -> Failure = Companion::failureOf,
) {
    private enum class Phase { IDLE, STARTING, STOPPING }

    private var phase = Phase.IDLE
    private var round = 0
    private var accepted = false
    private var failure = Failure.NONE
    private var code = 0
    private var ap = ShareDevice.Ap.UNKNOWN
    private var seen = ShareReport(State.UNKNOWN)
    private var supported: Boolean? = null
    private var readAt: Long? = null
    private var reading = false

    /** Null: an iPhone was there since, or nobody has to be. */
    private var untilMs: Long? = null
    private var changedMs = 0L
    private var watching = false
    private var undoing = false

    /** Why ways were not taken: class names and numbers, for the probe. */
    val trace = ArrayList<String>()

    @Synchronized
    fun report(): ShareReport {
        val age = readAt?.let { nowMs() - it }
        if (!reading && (age == null || age >= FRESH_MS)) {
            reading = true
            later(0, ::read)
        }
        if (untilMs != null) later(0, ::tick) // whoever asks is awake
        return now()
    }

    /** [net]: it is taken back when no iPhone is there after it. */
    @Synchronized
    fun on(ui: Boolean, net: Boolean = false): ShareReport {
        if (phase == Phase.STARTING || (phase == Phase.IDLE && (ap == ShareDevice.Ap.ON || ap == ShareDevice.Ap.STARTING))) return now()
        val mine = begin(Phase.STARTING)
        accepted = false
        if (net) begun()
        later(0) { start(mine, ui, 0, 0) }
        later(START_MS) { startDeadline(mine) }
        return now()
    }

    @Synchronized
    fun off(): ShareReport {
        if (phase == Phase.STOPPING || (phase == Phase.IDLE && (ap == ShareDevice.Ap.OFF || ap == ShareDevice.Ap.STOPPING))) return now()
        val mine = begin(Phase.STOPPING)
        later(0) {
            if (!undoing) proven()
            if (stopAny()) later(POLL_MS) { follow(mine) } else settle(mine)
        }
        later(STOP_MS) { settle(mine) }
        return now()
    }

    /** An iPhone has asked just now: it is there, also after the change. */
    @Synchronized
    fun seen(): ShareReport {
        if (untilMs != null && phase == Phase.IDLE && nowMs() - changedMs >= SETTLE_MS) {
            untilMs = null
            later(0) { runCatching { net?.save(null) } }
        }
        return report()
    }

    private fun begin(next: Phase): Int {
        phase = next
        undoing = false
        failure = Failure.NONE
        code = 0
        trace.clear()
        return ++round
    }

    // ------------------------------------------------------------ on the engine's own thread

    private fun start(mine: Int, ui: Boolean, from: Int, refusal: Int) {
        if (stale(mine)) return
        read()
        if (synchronized(this) { ap == ShareDevice.Ap.ON }) return settle(mine) // the user was faster
        for (way in from until device.ways) {
            try {
                device.start(way, ui) { result -> later(0) { onResult(mine, ui, way, result) } }
                later(POLL_MS) { follow(mine) }
                return
            } catch (e: Exception) {
                note(way, e)
            }
        }
        fail(mine, Failure.NOT_ALLOWED, refusal)
    }

    private fun onResult(mine: Int, ui: Boolean, way: Int, result: Int) {
        if (stale(mine)) return
        synchronized(this) { trace += "way $way: $result" }
        when (result) {
            OK, DUPLICATE_REQUEST -> {
                synchronized(this) { accepted = true }
                follow(mine)
            }
            // Refused before anything was done, so another way may be taken.
            NO_CHANGE_PERMISSION, NO_ACCESS_PERMISSION -> start(mine, ui, way + 1, result)
            else -> fail(mine, explain(result), result)
        }
    }

    /** Looks until what was asked for is there. */
    private fun follow(mine: Int) {
        if (stale(mine)) return
        read()
        val done = synchronized(this) {
            when (phase) {
                Phase.STARTING -> accepted && ap == ShareDevice.Ap.ON
                Phase.STOPPING -> ap == ShareDevice.Ap.OFF
                Phase.IDLE -> true
            }
        }
        if (done) settle(mine) else later(POLL_MS) { follow(mine) }
    }

    private fun startDeadline(mine: Int) {
        if (stale(mine)) return
        read()
        if (synchronized(this) { ap == ShareDevice.Ap.ON }) return settle(mine)
        // Nobody expects it any more: it must not come on later.
        stopAny()
        fail(mine, Failure.TIMEOUT, 0)
    }

    private fun settle(mine: Int) {
        read()
        synchronized(this) {
            if (mine != round || phase == Phase.IDLE) return
            val started = phase == Phase.STARTING
            phase = Phase.IDLE
            if (undoing && ap != ShareDevice.Ap.ON) failure = Failure.UNDONE
            if (started && untilMs != null) begun()
        }
    }

    private fun fail(mine: Int, why: Failure, number: Int) {
        read()
        synchronized(this) {
            if (mine != round || phase != Phase.STARTING) return
            phase = Phase.IDLE
            failure = why
            code = number
        }
        if (synchronized(this) { ap } != ShareDevice.Ap.ON) proven()
    }

    // ------------------------------------------------------------ the net

    /** It counts from now on, and from the change again when that has happened. */
    private fun begun() {
        val net = net ?: return
        changedMs = nowMs()
        untilMs = changedMs + UNDO_MS
        later(0) {
            runCatching { net.save(synchronized(this) { untilMs }) }
            net.hold(HOLD_MS)
            watch()
        }
    }

    private fun proven() {
        if (synchronized(this) { untilMs.also { untilMs = null } } != null) runCatching { net?.save(null) }
    }

    private fun watch() {
        if (watching) return
        watching = true
        later(WATCH_MS) {
            watching = false
            tick()
        }
    }

    private fun tick() {
        if (synchronized(this) { untilMs } == null) return
        read()
        if (look()) {
            net?.hold(2 * WATCH_MS)
            watch()
        }
    }

    /** False: there is nothing to wait for any more. */
    @Synchronized
    private fun look(): Boolean {
        val until = untilMs ?: return false
        when {
            phase != Phase.IDLE -> Unit
            ap != ShareDevice.Ap.ON -> { // taken back, or ended by somebody
                proven()
                return false
            }
            nowMs() >= until && net?.phoneCall() != true -> {
                off()
                undoing = true
            }
        }
        return true
    }

    /** Once, when the process starts: what an earlier one left. */
    fun recover() = later(0) {
        val left = net?.load() ?: return@later
        synchronized(this) { untilMs = minOf(left, nowMs() + UNDO_MS) }
        tick()
    }

    /** The server ends and nobody follows it. Waits. */
    fun end() {
        if (net?.load() != null && device.ap() == ShareDevice.Ap.ON) stopAny()
        proven()
    }

    // ------------------------------------------------------------

    private fun stopAny(): Boolean {
        for (way in 0 until device.ways) {
            try {
                device.stop(way)
                return true
            } catch (e: Exception) {
                note(way, e)
            }
        }
        return false
    }

    private fun note(way: Int, e: Exception) = synchronized(this) { trace += "way $way: ${(e.cause ?: e).javaClass.simpleName}" }

    @Synchronized
    private fun stale(mine: Int) = mine != round || phase == Phase.IDLE

    private fun read() {
        val ap = device.ap()
        val on = ap == ShareDevice.Ap.ON
        val supported = device.supported()
        val fresh = ShareReport(
            State.UNKNOWN, network = device.network(), clients = if (on) device.clients() else null, frequencyMhz = if (on) device.frequencyMhz() else 0,
        )
        synchronized(this) {
            this.ap = ap
            this.supported = supported
            seen = fresh
            readAt = nowMs()
            reading = false
            if (on && phase == Phase.IDLE) { // also the user's own doing
                failure = Failure.NONE
                code = 0
            }
        }
    }

    private fun now(): ShareReport {
        val state = when (phase) {
            Phase.STARTING -> State.STARTING
            Phase.STOPPING -> State.STOPPING
            Phase.IDLE -> when (ap) {
                ShareDevice.Ap.UNKNOWN -> if (readAt == null) State.UNKNOWN else State.UNSUPPORTED
                ShareDevice.Ap.STARTING -> State.STARTING
                ShareDevice.Ap.ON -> State.ON
                ShareDevice.Ap.STOPPING -> State.STOPPING
                ShareDevice.Ap.OFF -> if (failure != Failure.NONE) State.FAILED else if (supported == false) State.UNSUPPORTED else State.OFF
            }
        }
        val failed = state == State.FAILED
        val undoS = untilMs?.takeIf { state == State.ON }?.let { ((it - nowMs() + 999) / 1_000).coerceAtLeast(1).toInt() } ?: 0
        return ShareReport(state, if (failed) failure else Failure.NONE, if (failed) code else 0, seen.network, seen.clients, seen.frequencyMhz, undoS)
    }

    companion object {
        const val START_MS = 30_000L
        const val STOP_MS = 10_000L
        const val POLL_MS = 400L
        const val FRESH_MS = 500L
        const val UNDO_MS = 60_000L
        const val SETTLE_MS = 5_000L
        const val WATCH_MS = 5_000L
        private const val HOLD_MS = 75_000L

        private const val OK = 0
        private const val SERVICE_UNAVAILABLE = 2
        private const val NO_CHANGE_PERMISSION = 14
        private const val NO_ACCESS_PERMISSION = 15
        private const val DUPLICATE_REQUEST = 18

        /** TetheringManager.TETHER_ERROR_*, of Bluetooth: 2 is that it is off. */
        fun bluetoothFailureOf(result: Int): Failure = if (result == SERVICE_UNAVAILABLE) Failure.BLUETOOTH else failureOf(result).let { if (it == Failure.WIFI) Failure.BLUETOOTH else it }

        /** The same of Wi-Fi. */
        fun failureOf(result: Int): Failure = when (result) {
            3, NO_CHANGE_PERMISSION, NO_ACCESS_PERMISSION -> Failure.NOT_ALLOWED // 3: UNSUPPORTED, also by a user restriction
            11, 13 -> Failure.CARRIER // PROVISIONING_FAILED, ENTITLEMENT_UNKNOWN
            4, 5, 6, 8, 10, 12 -> Failure.WIFI // interface, internal, forwarding, configuration, DHCP
            else -> Failure.OTHER
        }
    }
}
