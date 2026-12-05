package dev.simbridge.controls

import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import dev.simbridge.server.ControlReport
import dev.simbridge.server.ControlRequests
import dev.simbridge.server.NetworkMode

/**
 * The settings that an iPhone may change, in the app (`controls.md`). Reads every value itself; changes what it may, and the shell server
 * ([dev.simbridge.server.ControlEngine]) the rest. Any thread; Android is behind [world].
 */
internal class ControlCenter(private val world: World) : ControlsPort {
    /** Nothing here may wait, or call back before it returns. */
    interface World {
        /** The user's switch. Kept. */
        var allowed: Boolean

        /** A server that can do it is connected. */
        val helper: Boolean
        fun ask(request: (ControlRequests) -> ControlReport, then: (ControlReport?) -> Unit)

        /** Null: this phone does not have it. */
        fun read(control: Control): Reading?

        /** The app changes it itself. False: it may not, or could not. */
        fun own(control: Control, value: Int): Boolean

        /** Not while the phone sleeps. */
        fun later(delayMs: Long, action: () -> Unit)

        /** Wakes the phone and calls [ControlCenter.onAlarm], null = not. */
        fun alarm(atMs: Long?)

        /** While something is under way the phone must not fall asleep. */
        fun hold(on: Boolean)

        /** Tell [ControlCenter.onHint] when a value may be different. */
        fun watch(on: Boolean)

        /** [ControlCenter.items] may answer differently. */
        fun changed()

        /** Runs on in sleep. */
        fun nowMs(): Long
        fun wallMs(): Long
    }

    /** [value] null: Android does not say, or there is none. [reason]: why it cannot be changed now, besides the server. */
    data class Reading(val value: Int?, val most: Int = 0, val reason: Reason = Reason.REASON_UNSPECIFIED)

    /** What an iPhone changed last, in memory only. */
    data class Last(val control: Control, val value: Int, val atMs: Long)

    private class Wish(val value: Int, val beganMs: Long)

    private val wishes = LinkedHashMap<Control, Wish>()

    /** What came while one was under way: the newest begins when that is over. */
    private val next = HashMap<Control, Int>()
    private val failed = HashMap<Control, Pair<Reason, Long>>()

    /** Null: the server was not asked yet. */
    private var report: ControlReport? = null
    private var reportMs = 0L
    private var polling = false

    private var modes: Map<Control, NetworkMode>? = null

    /** For the first reading of them. */
    private var looks = 0

    /** Until then the server may take one back because the SIM found no network. */
    private var modesUntilMs = 0L
    private var held = false
    private var connected = false

    var last: Last? = null
        @Synchronized get
        private set

    override val allowed: Boolean get() = world.allowed

    /** The user of this phone. */
    @Synchronized
    fun allow(on: Boolean) {
        world.allowed = on
        world.changed()
    }

    @Synchronized
    override fun items(): List<ControlItem> {
        val now = world.nowMs()
        failed.values.removeAll { now - it.second >= REMEMBER_MS }
        return ALL.map { control -> item(control, now) }
    }

    private fun item(control: Control, now: Long): ControlItem {
        val item = ControlItem.newBuilder().setControl(control)
        val reading = world.read(control) ?: return item.setReason(Reason.NOT_ON_THIS_PHONE).build()
        item.setMost(reading.most).setReason(
            if (reading.reason == Reason.REASON_UNSPECIFIED && control !in OWN && !world.helper) Reason.NEEDS_HELPER else reading.reason,
        )
        reading.value?.let { item.setKnown(true).setValue(it) }
        if (control in ControlsPort.NETWORK_MODES && world.helper) {
            val mode = modes?.get(control) ?: return item.setReason(Reason.NOT_ON_THIS_PHONE).build()
            item.setKnown(true).setValue(mode.value).addAllOptions(mode.options)
        }
        item.setWorking(control in wishes || (world.helper && report?.working?.contains(control) == true))
        (failed[control]?.first ?: report?.failed?.get(control)?.takeIf { now - reportMs < REMEMBER_MS })?.let { if (!item.working) item.setFailed(it) }
        report?.undo?.get(control)?.let { item.setUndoInS((it - (now - reportMs) / 1_000).coerceAtLeast(1).toInt()) }
        return item.build()
    }

    // ------------------------------------------------------------ what is wanted

    @Synchronized
    override fun set(control: Control, value: Int) {
        if (control in wishes) {
            if (control in VALUES || control in ControlsPort.NETWORK_MODES) next[control] = value
            return
        }
        val wish = Wish(value, world.nowMs())
        wishes[control] = wish
        failed.remove(control)
        report = report?.run { copy(failed = failed - control) }
        world.later(ANSWER_FIRST_MS) { perform(control, wish) }
        publish()
    }

    @Synchronized
    private fun perform(control: Control, wish: Wish) {
        if (wishes[control] !== wish) return
        val own = control in OWN && world.own(control, wish.value)
        if (own && control !in VALUES) return end(control, wish, null)
        if (own) verify(control, wish, 0) { viaHelper(control, wish) } else viaHelper(control, wish)
    }

    private fun viaHelper(control: Control, wish: Wish) {
        if (control == Control.FLASHLIGHT) return end(control, wish, Reason.FAILED) // the server has no way
        if (!world.helper) return end(control, wish, if (control in OWN) Reason.NOT_ALLOWED else Reason.NEEDS_HELPER)
        world.ask({ it.controlSet(control, wish.value) }) { answer ->
            synchronized(this) {
                if (answer == null) end(control, wish, Reason.FAILED) else follow(control, wish, answer)
            }
        }
    }

    /** Until the server has done it. It may be away for a moment, for example while Wi-Fi is. */
    private fun follow(control: Control, wish: Wish, answer: ControlReport?) {
        if (wishes[control] !== wish) return
        if (answer != null) take(answer)
        when {
            world.nowMs() - wish.beganMs >= FOLLOW_MS -> end(control, wish, Reason.FAILED)
            answer == null || control in answer.working -> world.later(if (answer == null) AWAY_MS else POLL_MS) {
                synchronized(this) {
                    if (wishes[control] === wish) world.ask({ it.controlState() }) { next -> synchronized(this) { follow(control, wish, next) } }
                }
            }
            control in answer.failed -> end(control, wish, answer.failed.getValue(control))
            control in ControlsPort.NETWORK_MODES -> look { end(control, wish, null) } // what it reads as now, with the end
            control !in VALUES -> end(control, wish, null)
            else -> verify(control, wish, 0) { end(control, wish, Reason.FAILED) }
        }
    }

    /** Only what was read back is done. */
    private fun verify(control: Control, wish: Wish, look: Int, otherwise: () -> Unit) {
        if (wishes[control] !== wish) return
        when {
            world.read(control)?.value == wish.value -> end(control, wish, null)
            look >= LOOKS -> otherwise()
            else -> world.later(LOOK_MS) { synchronized(this) { verify(control, wish, look + 1, otherwise) } }
        }
    }

    private fun end(control: Control, wish: Wish, why: Reason?) {
        if (wishes[control] !== wish) return
        wishes.remove(control)
        report = report?.run { copy(working = working - control) }
        if (why == null) last = Last(control, wish.value, world.wallMs()) else failed[control] = why to world.nowMs()
        if (control in ControlsPort.NETWORK_MODES) {
            looks = 0
            modesUntilMs = world.nowMs() + MODES_MS
            poll()
        }
        next.remove(control)?.let { if (it != wish.value) set(control, it) }
        publish()
    }

    // ------------------------------------------------------------ the net

    @Synchronized
    override fun seen() {
        val known = report
        // The network modes are known by asking only.
        if (!allowed || !world.helper || (known != null && known.undo.isEmpty() && world.nowMs() - reportMs < STALE_MS)) return
        look(seen = true)
    }

    /** It may be time: the server looks when it is asked, also when its own timer slept. */
    @Synchronized
    fun onAlarm() = look()

    private fun look(seen: Boolean = false, then: () -> Unit = {}) {
        if (!world.helper) return then()
        var read: Map<Control, NetworkMode>? = null
        world.ask({
            read = it.networkModes()
            if (seen) it.controlSeen() else it.controlState()
        }) { answer ->
            synchronized(this) {
                if (answer != null) take(answer, read)
                then()
            }
        }
    }

    private fun take(answer: ControlReport, read: Map<Control, NetworkMode>?) {
        take(answer)
        if (read != null) {
            if (read != modes) world.changed()
            modes = read
        } else if (looks < MODE_LOOKS) { // it reads them while it answers
            looks++
            world.later(AWAY_MS) { synchronized(this) { look() } }
        }
    }

    private fun take(answer: ControlReport) {
        val before = report
        report = answer
        reportMs = world.nowMs()
        val undo = answer.undo.values.maxOrNull()
        if (undo != null) {
            world.alarm(reportMs + undo * 1_000L + LATE_MS)
            poll()
        } else if (before?.undo?.isNotEmpty() == true) {
            world.alarm(null)
        }
        publish()
    }

    private fun poll() {
        if (polling) return
        polling = true
        world.later(NET_MS) {
            synchronized(this) {
                polling = false
                if (report?.undo?.isNotEmpty() == true || world.nowMs() < modesUntilMs) {
                    if (world.helper) look()
                    poll()
                }
            }
        }
    }

    // ------------------------------------------------------------ what changes

    override fun watch(watching: Boolean) = world.watch(watching)

    /** The server came or went, or Android changed something. */
    @Synchronized
    fun onHint() {
        val now = world.helper
        if (now != connected) {
            connected = now
            looks = 0
            if (!now) modes = null else look()
        }
        world.changed()
    }

    private fun publish() {
        val busy = wishes.isNotEmpty() || report?.undo?.isNotEmpty() == true
        if (busy != held) {
            held = busy
            world.hold(busy)
        }
        world.changed()
    }

    companion object {
        /** The iPhone's answer must have left before a radio changes. */
        const val ANSWER_FIRST_MS = 400L
        const val POLL_MS = 400L
        const val AWAY_MS = 1_000L
        const val FOLLOW_MS = 60_000L
        const val LOOK_MS = 250L
        const val LOOKS = 12
        const val NET_MS = 5_000L
        const val LATE_MS = 2_000L
        const val REMEMBER_MS = 60_000L
        const val STALE_MS = 10_000L
        const val MODE_LOOKS = 5
        const val MODES_MS = 150_000L

        val ALL = Control.values().filter { it != Control.CONTROL_UNSPECIFIED && it != Control.UNRECOGNIZED }

        /** What Android lets an app change; the server where it did not. */
        val OWN = setOf(Control.FLASHLIGHT, Control.MEDIA, Control.RING_VOLUME, Control.SOUND_MODE)

        /** What the app can read back. */
        private val VALUES = ALL - setOf(Control.MEDIA, Control.REFRESH_NETWORK, Control.RESTART) - ControlsPort.NETWORK_MODES.toSet()
    }
}
