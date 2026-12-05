package dev.simbridge.server

import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.SharingState.Band
import dev.simbridge.protocol.v1.SharingState.Failure
import dev.simbridge.protocol.v1.SharingState.Internet
import dev.simbridge.protocol.v1.SharingState.Security
import dev.simbridge.protocol.v1.SharingState.State

/**
 * One way of internet sharing in the app, over Wi-Fi or Bluetooth: for the screen and for the iPhones. The shell server does it
 * ([ShareEngine]); this asks it as often as somebody wants to know, and keeps the user's timer. Any thread; Android is behind [world].
 */
internal class SharingControl(private val world: World) {
    /** Nothing here may wait, or call back before it returns. */
    interface World {
        /** A server that can do it is connected. */
        val connected: Boolean

        /** This Android has a way for a helper. */
        val possible: Boolean get() = true
        fun ask(request: (ShareRequests) -> ShareReport, then: (ShareReport?) -> Unit)

        /** As every app can see it, without the server. */
        fun hotspotOn(): Boolean
        fun internet(): Internet
        fun mayDropWifi(): Boolean

        /** Not while the phone sleeps. */
        fun later(delayMs: Long, action: () -> Unit)

        /** The server is wanted for sharing and is not there: start it, if that is possible now. */
        fun startServer() = Unit

        /** Sharing has just begun: is the server still there? */
        fun checkServer() = Unit

        /** [SharingControl.state] may answer differently. */
        fun changed()

        /** While something is under way the phone must not fall asleep. */
        fun hold(on: Boolean)

        /** Runs on in sleep, and not over a restart of the phone. */
        fun nowMs(): Long

        /** The user's setting, 0 = none. Kept. */
        var minutes: Int

        /** When it is to end, null = never. Kept, also when the process ends; wakes the phone and calls [SharingControl.onTimer]. */
        var deadlineMs: Long?
    }

    private var report: ShareReport? = null

    /** A wish the server has not answered yet. */
    private var wish: Boolean? = null
    private var round = 0

    /** Switched on here, so the timer is for it. */
    private var ours = false
    private var asking = false
    private var askAgain = false
    private var polling = 0
    private var held = false
    private var screen = false
    private var iphone = false
    private var told: Pair<SharingState, Int>? = null

    /** The timer's end was tried, and tried again. */
    private var tried = false
    private var trying = false

    // ------------------------------------------------------------ what it is

    @Synchronized
    fun state(): SharingState {
        val out = SharingState.newBuilder().setState(stateNow()).setInternet(world.internet()).setMayDropWifi(world.mayDropWifi())
        val report = report
        if (out.state == State.FAILED && report != null) out.setFailure(failure(report.failure)).setFailureCode(report.code)
        val network = report?.network
        if (network == null) {
            out.setNetworkUnknown(true)
        } else {
            out.setSsid(network.ssid).setPassphrase(network.passphrase).setSecurity(security(network.security))
        }
        if (out.state == State.ON && report != null && world.connected) {
            report.clients?.let { out.setClientsKnown(true).setClients(it) }
            out.setBand(band(report.frequencyMhz))
        }
        world.deadlineMs?.let { if (out.state == State.ON) out.setEndsInS(((it - world.nowMs()) / 1_000).coerceIn(1, 86_400).toInt()) }
        return out.build()
    }

    /** Seconds until it is taken back, unless an iPhone is there; 0 = it is not. */
    val undoS: Int @Synchronized get() = if (stateNow() == State.ON && world.connected) report?.undoS ?: 0 else 0

    private fun stateNow(): State {
        if (!world.connected) return if (world.hotspotOn()) State.ON else if (world.possible) State.NEEDS_SERVER else State.UNSUPPORTED
        wish?.let { return if (it) State.STARTING else State.STOPPING }
        return when (report?.state) {
            null, ShareReport.State.UNKNOWN -> if (world.hotspotOn()) State.ON else State.OFF
            ShareReport.State.OFF -> State.OFF
            ShareReport.State.STARTING -> State.STARTING
            ShareReport.State.ON -> State.ON
            ShareReport.State.STOPPING -> State.STOPPING
            ShareReport.State.FAILED -> State.FAILED
            ShareReport.State.UNSUPPORTED -> State.UNSUPPORTED
        }
    }

    // ------------------------------------------------------------ what is wanted

    fun switch(on: Boolean) = wish(on, ui = false, delayMs = ANSWER_FIRST_MS)

    /** On the phone itself, where Android may ask the user what the carrier wants. */
    fun switchHere(on: Boolean) = wish(on, ui = true, delayMs = 0)

    @Synchronized
    private fun wish(on: Boolean, ui: Boolean, delayMs: Long) {
        if (!world.connected) {
            // Not queued; but the next wish shall find it, and without Wi-Fi it could not be started any more.
            if (on) world.startServer()
            return
        }
        when (stateNow()) {
            State.ON, State.STARTING -> if (on) return
            State.OFF, State.STOPPING, State.FAILED, State.UNSUPPORTED -> if (!on) return
            else -> Unit
        }
        wish = on
        ours = on
        val mine = ++round
        world.later(delayMs) { send(mine, on, ui) }
        publish()
    }

    @Synchronized
    private fun send(mine: Int, on: Boolean, ui: Boolean) {
        if (mine != round) return
        world.ask({ if (on) it.shareOn(ui) else it.shareOff() }) { answer ->
            synchronized(this) {
                if (mine == round) {
                    wish = null
                    take(answer)
                }
            }
        }
    }

    @Synchronized
    fun look() = ask()

    /** An iPhone has just asked: the link works, also after what was switched on last. */
    @Synchronized
    fun seen() {
        if (undoS > 0) world.ask({ it.shareSeen() }) { answer -> synchronized(this) { if (wish == null) take(answer) } }
    }

    @Synchronized
    fun watch(watching: Boolean) {
        iphone = watching
        if (watching) ask()
    }

    /** The page is shown. */
    @Synchronized
    fun show(shown: Boolean) {
        screen = shown
        if (shown) ask()
    }

    /** Android said something about the hotspot, or the server came or went. */
    @Synchronized
    fun onHint() {
        if (!world.connected) {
            round++ // what was not sent is not wanted later
            wish = null
            if (!world.hotspotOn()) ended()
        }
        ask()
        publish()
    }

    // ------------------------------------------------------------ asking

    private fun ask() {
        if (!world.connected) return
        if (asking) {
            askAgain = true
            return
        }
        asking = true
        val mine = round
        world.ask({ it.shareState() }) { answer ->
            synchronized(this) {
                asking = false
                if (mine == round && wish == null) take(answer)
                if (askAgain) {
                    askAgain = false
                    ask()
                }
            }
        }
    }

    private fun take(answer: ShareReport?) {
        if (answer != null) report = answer
        when (if (answer == null) null else stateNow()) {
            State.ON -> {
                if (ours) {
                    ours = false
                    if (world.minutes > 0) arm()
                    world.later(CHECK_MS) { synchronized(this) { check() } }
                }
                if (world.deadlineMs.let { it != null && it <= world.nowMs() }) again(if (tried) AGAIN_MS else 0)
            }
            State.OFF, State.FAILED, State.UNSUPPORTED -> ended()
            else -> Unit
        }
        publish()
        next()
    }

    /** Wi-Fi may be gone by now, and with it what keeps the server. */
    private fun check() {
        if (stateNow() != State.ON) return
        // Asking also finds a connection that only seems to be there.
        world.ask({ it.shareState() }) { world.checkServer() }
    }

    private fun ended() {
        ours = false
        tried = false
        if (world.deadlineMs != null) world.deadlineMs = null
    }

    private fun next() {
        val state = stateNow()
        val delay = when {
            !world.connected -> return
            state == State.STARTING || state == State.STOPPING || report == null || report?.state == ShareReport.State.UNKNOWN -> SOON_MS
            screen || undoS > 0 -> WATCH_MS
            state == State.ON && iphone -> FAR_MS // and whenever Android says something
            else -> return
        }
        val mine = ++polling
        world.later(delay) { synchronized(this) { if (mine == polling) ask() } }
    }

    private fun publish() {
        val state = stateNow()
        val busy = state == State.STARTING || state == State.STOPPING
        if (busy != held) {
            held = busy
            world.hold(busy)
        }
        val now = state() to undoS
        if (now == told) return
        told = now
        world.changed()
    }

    // ------------------------------------------------------------ the user's timer

    val minutes: Int get() = world.minutes

    /** Also for a hotspot that is on now, whoever switched it on. */
    @Synchronized
    fun setMinutes(minutes: Int) {
        world.minutes = minutes.coerceIn(0, MAX_MINUTES)
        if (minutes <= 0) world.deadlineMs = null else if (stateNow() == State.ON) arm()
        publish()
    }

    private fun arm() {
        world.deadlineMs = world.nowMs() + world.minutes * 60_000L
    }

    /** The time may be over. Without the server it is done as soon as the server is back. */
    @Synchronized
    fun onTimer() {
        val end = world.deadlineMs ?: return
        val left = end - world.nowMs()
        if (left > 0) {
            world.deadlineMs = end // came early
            return
        }
        if (!world.connected) return if (world.hotspotOn()) Unit else ended()
        tried = true
        wish(on = false, ui = false, delayMs = 0)
    }

    private fun again(delayMs: Long) {
        if (trying) return
        trying = true
        world.later(delayMs) {
            synchronized(this) { trying = false }
            onTimer()
        }
    }

    companion object {
        const val MAX_MINUTES = 24 * 60

        /** The iPhone's answer must have left before Wi-Fi goes. */
        const val ANSWER_FIRST_MS = 400L
        const val SOON_MS = 700L
        const val CHECK_MS = 8_000L
        const val WATCH_MS = 3_000L
        const val FAR_MS = 15_000L
        const val AGAIN_MS = 60_000L

        private fun failure(f: ShareReport.Failure): Failure = when (f) {
            ShareReport.Failure.NONE -> Failure.FAILURE_UNSPECIFIED
            ShareReport.Failure.NOT_ALLOWED -> Failure.NOT_ALLOWED
            ShareReport.Failure.CARRIER -> Failure.CARRIER
            ShareReport.Failure.WIFI -> Failure.WIFI
            ShareReport.Failure.TIMEOUT -> Failure.TIMEOUT
            ShareReport.Failure.OTHER -> Failure.OTHER
            ShareReport.Failure.BLUETOOTH -> Failure.BLUETOOTH
            ShareReport.Failure.UNDONE -> Failure.UNDONE
        }

        /** SoftApConfiguration.SECURITY_TYPE_*; the enhanced open ones (4, 5) have no name here. */
        private fun security(type: Int): Security = when (type) {
            0 -> Security.OPEN
            1 -> Security.WPA2
            2 -> Security.WPA2_WPA3
            3 -> Security.WPA3
            else -> Security.SECURITY_UNSPECIFIED
        }

        fun band(mhz: Int): Band = when (mhz) {
            in 2_400..2_500 -> Band.GHZ_2
            in 4_900..5_924 -> Band.GHZ_5
            in 5_925..7_200 -> Band.GHZ_6
            in 57_000..71_000 -> Band.GHZ_60
            else -> Band.BAND_UNSPECIFIED
        }
    }
}
