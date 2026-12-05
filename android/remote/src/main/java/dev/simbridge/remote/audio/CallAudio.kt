package dev.simbridge.remote.audio

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.link.Loop
import java.util.concurrent.Executor

/** The microphone and the speaker of this phone as [CallAudio] uses them. On the loop. [PumpDevice] is the real one. */
interface SoundDevice {
    interface Events {
        /** It runs. [isHeard]: with the microphone. */
        fun onStarted(isHeard: Boolean)
        fun onFailed()

        /** The hardware needs a new start. */
        fun onRestartNeeded()

        /** Android gives this app silence instead of the microphone, or not any more. */
        fun onSilenced(on: Boolean)
    }

    var events: Events

    /** The permission is there. */
    val mayRecord: Boolean

    /** Runs until [stop]. Starting again replaces what runs. Does not wait. */
    fun start(sound: CallSound, usesMicrophone: Boolean, isMuted: Boolean)

    /** Goes on with another connection, or without one for a moment: silence, and nothing is sent. */
    fun replace(sound: CallSound?)
    fun stop()

    /** Frames are not sent from the moment this returns. */
    fun setMuted(on: Boolean)

    /** The call is heard with something else. */
    fun routeChanged()

    /** For the debug log. */
    fun numbers(): String = ""
}

/** [SoundDevice] over [SoundHardware]. Opening may take long with a Bluetooth headset, so it is done on [worker], one after the other. */
class PumpDevice(private val loop: Loop, private val worker: Executor, private val hardware: SoundHardware, private val permitted: () -> Boolean) : SoundDevice {
    override lateinit var events: SoundDevice.Events
    private val gate = RestartGate()
    private var pump: SoundPump? = null
    private var sound: CallSound? = null
    private var isMuted = true

    /** Counts the starts: what was begun for an older one is closed again. */
    private var run = 0

    override val mayRecord: Boolean get() = permitted()

    override fun start(sound: CallSound, usesMicrophone: Boolean, isMuted: Boolean) {
        stop()
        val mine = ++run
        this.sound = sound
        this.isMuted = isMuted
        worker.execute {
            val speaker = hardware.speaker()
            val microphone = if (speaker != null && usesMicrophone) hardware.microphone() else null
            loop.post { opened(mine, microphone, speaker) }
        }
    }

    private fun opened(mine: Int, microphone: SoundHardware.Microphone?, speaker: SoundHardware.Speaker?) {
        if (run != mine || speaker == null) {
            worker.execute {
                microphone?.close()
                speaker?.close()
            }
            if (run == mine) events.onFailed()
            return
        }
        pump = SoundPump(microphone, speaker, sound, isMuted) {
            loop.post { if (run == mine && gate.mayRestart(loop.nowMs())) events.onRestartNeeded() }
        }.also { it.start() }
        events.onStarted(microphone != null)
    }

    override fun replace(sound: CallSound?) {
        this.sound = sound
        pump?.use(sound)
    }

    override fun stop() {
        run++
        sound = null
        val old = pump ?: return
        pump = null
        // At once, whatever the hardware does.
        old.isMuted = true
        old.use(null)
        worker.execute { old.stop() }
    }

    override fun setMuted(on: Boolean) {
        isMuted = on
        pump?.isMuted = on
    }

    override fun routeChanged() = gate.routeChanged(loop.nowMs(), isOurs = false)
    override fun numbers(): String = pump?.takeNumbers().orEmpty()
}

/** What the call screen says about the sound of this phone. */
sealed interface CallAudioState {
    /** Why there is none. The SIM phone is then the place to speak and listen. */
    enum class Problem {
        /** The phone did not agree over Bluetooth, or that broke again and again. */
        BLUETOOTH,

        /** No connection to the phone at all. */
        NO_CONNECTION,

        /** The same over Wi-Fi. */
        REFUSED,

        /** This phone could not start its sound. */
        DEVICE,
    }

    /** No call that is on this phone. */
    data object None : CallAudioState
    data object Connecting : CallAudioState

    /** [isHeard]: the microphone is there, so the other side hears something. */
    data class Active(val isHeard: Boolean) : CallAudioState
    data class Unavailable(val problem: Problem) : CallAudioState
}

/**
 * Opens the sound of the call that is on this phone, joins it with the microphone and the speaker, and ends it with the call. Never records, stores or logs
 * sound. On the loop.
 *
 * Two things must come together, in any order: the connection to the SIM phone, and Telecom's word that the call has the sound of this phone.
 */
class CallAudio(
    private val loop: Loop,
    /** [SoundCarrier.open] */
    private val open: (callId: String, done: (CallSound?) -> Unit) -> (() -> Unit),
    private val device: SoundDevice,
    /** A call is here: Wi-Fi is kept beside Bluetooth. */
    private val setCallActive: (Boolean) -> Unit,
    private val numbers: SoundNumbers = SoundNumbers(),
    private val timing: Timing = Timing(),
    /** Debug builds only: counts and times. */
    private val log: ((String) -> Unit)? = null,
) {
    class Timing(
        /** How long the connection is tried before the screen says that there is no sound. */
        val giveUpMs: Long = 15_000,
        /** Between two attempts that failed. */
        val retryMs: Long = 1_000,
        /** Between two attempts after giving up. */
        val slowRetryMs: Long = 10_000,
        /** Sound that broke after at least this long is opened again at once. */
        val steadyMs: Long = 1_000,
    )

    /** The call whose sound belongs here. */
    data class Wanted(
        val id: String,
        val callId: String,
        /** False: dialing, as far as the phone knows. */
        val isAnswered: Boolean,
        /** The phone holds it: no sound flows, and none can be opened. */
        val isHeld: Boolean = false,
        val isMuted: Boolean = false,
    ) {
        val isSilent: Boolean get() = isMuted || isHeld
    }

    var state: CallAudioState = CallAudioState.None
        private set(value) {
            if (field == value) return
            field = value
            onChange()
        }
    var onChange: () -> Unit = {}

    /** The sound hardware runs. */
    var isRunning = false
        private set

    /** The last time without a connection in a call that had one. */
    var lastGapMs: Long? = null
        private set

    private var wanted: Wanted? = null

    /** A call is being answered or placed: the Wi-Fi connection is prepared. */
    private var isPreparing = false
    private var way: TransportKind? = null
    private var isSessionActive = false
    private var sound: CallSound? = null
    private var brokeAt: Long? = null

    /** Null: not started. Asked for with the microphone, or without. */
    private var startedWithMicrophone: Boolean? = null
    private var isHeard = false
    private var isSilenced = false
    private var deviceFailed = false

    /** Counts the attempts: an older one changes nothing any more. */
    private var attempt = 0
    private var giveUpOpening: (() -> Unit)? = null
    private var retry: Loop.Timer? = null
    private var deadline = 0L
    private var gaveUp: CallAudioState.Problem? = null
    private var keepsWifi = false

    init {
        device.events = object : SoundDevice.Events {
            override fun onStarted(isHeard: Boolean) {
                this@CallAudio.isHeard = isHeard
                refresh()
            }

            override fun onFailed() {
                stopDevice()
                deviceFailed = true
                refresh()
            }

            override fun onRestartNeeded() = restart()

            override fun onSilenced(on: Boolean) {
                isSilenced = on
                refresh()
            }
        }
    }

    // ------------------------------------------------------------ what happens

    /** The call that is here now, if any. */
    fun update(new: Wanted?, isPreparing: Boolean) {
        this.isPreparing = isPreparing
        val old = wanted
        wanted = new
        if (new?.callId != old?.callId) {
            // From one call to the other the hardware goes on, silent.
            if (new != null && old != null) leaveSound() else end()
            if (new != null) begin()
        } else if (new != null && old != null && ((new.isAnswered && !old.isAnswered) || (old.isHeld && !new.isHeld))) {
            tryNow()
        }
        if (new != null) device.setMuted(new.isSilent)
        refresh()
    }

    /** Where messages go; null: no connection. */
    fun linkChanged(new: TransportKind?) {
        if (new == way) return
        way = new
        if (new != null) tryNow()
        refresh()
    }

    /** Telecom says that the call has the sound of this phone, or not any more. */
    fun sessionActivated() {
        if (isSessionActive) return
        isSessionActive = true
        deviceFailed = false
        refresh()
    }

    fun sessionDeactivated() {
        if (!isSessionActive) return
        isSessionActive = false
        stopDevice()
        refresh()
    }

    fun routeChanged() = device.routeChanged()

    /** The permission may have come, or Android may give the microphone now. */
    fun microphoneChanged() {
        if (isSilenced && isRunning) restart() else refresh()
    }

    val mayRecord: Boolean get() = device.mayRecord

    // ------------------------------------------------------------ the connection

    private fun begin() {
        gaveUp = null
        deviceFailed = false
        deadline = loop.nowMs() + timing.giveUpMs
        tryOpening()
    }

    private fun tryOpening() {
        retry?.cancel()
        giveUpOpening?.invoke()
        giveUpOpening = null
        val mine = ++attempt
        val now = wanted ?: return
        if (now.isHeld) {
            // Opened as soon as it goes on.
            deadline = loop.nowMs() + timing.giveUpMs
            return again(mine, timing.retryMs)
        }
        if (way == null) return failed(mine, CallAudioState.Problem.NO_CONNECTION)
        giveUpOpening = open(now.callId) { opened ->
            if (attempt != mine) {
                opened?.stop()
            } else {
                giveUpOpening = null
                if (opened == null) failed(mine, problem()) else opened(mine, opened)
            }
        }
    }

    private fun problem() = when (way) {
        null -> CallAudioState.Problem.NO_CONNECTION
        TransportKind.TCP -> CallAudioState.Problem.REFUSED
        else -> CallAudioState.Problem.BLUETOOTH
    }

    private fun opened(mine: Int, opened: CallSound) {
        val at = loop.nowMs()
        brokeAt?.let {
            lastGapMs = at - it
            log?.invoke("reopened after ${at - it} ms")
        }
        brokeAt = null
        sound = opened
        gaveUp = null
        opened.onEnded = { wasStopped -> ended(mine, opened, at, wasStopped) }
        if (log != null) measure(opened)
        refresh()
    }

    private fun ended(mine: Int, old: CallSound, openedAt: Long, wasStopped: Boolean) {
        numbers.note(old.numbers)
        log?.invoke("ended ${old.numbers}")
        if (sound === old) {
            sound = null
            brokeAt = if (wasStopped) null else loop.nowMs()
            // The hardware goes on for a while: starting it again takes longer than another connection.
            device.replace(null)
        }
        if (attempt != mine) return
        if (wasStopped) {
            // The end of the call is on its way, or another phone took the sound.
            gaveUp = if (old.way == TransportKind.TCP) CallAudioState.Problem.REFUSED else CallAudioState.Problem.BLUETOOTH
            return refresh()
        }
        deadline = loop.nowMs() + timing.giveUpMs
        if (loop.nowMs() - openedAt >= timing.steadyMs) tryOpening() else failed(mine, problem())
        refresh()
    }

    private fun failed(mine: Int, problem: CallAudioState.Problem) {
        if (loop.nowMs() >= deadline) gaveUp = problem
        again(mine, if (gaveUp == null) timing.retryMs else timing.slowRetryMs)
        refresh()
    }

    private fun again(mine: Int, ms: Long) {
        retry = loop.later(ms) { if (attempt == mine) tryOpening() }
    }

    /** Something changed that can make it work. */
    private fun tryNow() {
        if (wanted == null || sound != null || giveUpOpening != null) return
        begin()
        refresh()
    }

    private fun end() {
        stopDevice()
        leaveSound()
    }

    /** Nothing of that call is heard any more, and nothing is sent to it. */
    private fun leaveSound() {
        attempt++
        retry?.cancel()
        giveUpOpening?.invoke()
        giveUpOpening = null
        gaveUp = null
        brokeAt = null
        val old = sound ?: return
        device.replace(null)
        sound = null
        old.stop()
    }

    // ------------------------------------------------------------ microphone and speaker

    private fun refresh() {
        // Wi-Fi is kept for a call, but not once there is no hope: Bluetooth then does the rest.
        val keeps = (wanted != null && gaveUp == null) || (wanted == null && isPreparing)
        if (keeps != keepsWifi) {
            keepsWifi = keeps
            setCallActive(keeps)
        }
        if (gaveUp != null && sound == null) stopDevice()
        startDevice()
        state = current()
    }

    private fun current(): CallAudioState = when {
        wanted == null -> CallAudioState.None
        deviceFailed -> CallAudioState.Unavailable(CallAudioState.Problem.DEVICE)
        isRunning && sound != null -> CallAudioState.Active(isHeard && !isSilenced)
        sound == null && gaveUp != null -> CallAudioState.Unavailable(gaveUp!!)
        else -> CallAudioState.Connecting
    }

    private fun startDevice() {
        val sound = sound ?: return
        val wanted = wanted ?: return
        if (!isSessionActive || deviceFailed) return
        val uses = device.mayRecord
        device.setMuted(wanted.isSilent)
        if (isRunning && uses == startedWithMicrophone) return device.replace(sound)
        isRunning = true
        startedWithMicrophone = uses
        // Until the hardware says otherwise.
        isHeard = uses
        isSilenced = false
        device.start(sound, uses, wanted.isSilent)
    }

    private fun stopDevice() {
        device.stop()
        isRunning = false
        startedWithMicrophone = null
        isHeard = false
    }

    /** The hardware stands still, or something gave it back. */
    private fun restart() {
        if (!isSessionActive || wanted == null) return
        stopDevice()
        deviceFailed = false
        refresh()
    }

    private fun measure(mine: CallSound) {
        loop.later(MEASURE_MS) {
            if (sound !== mine || mine.isEnded) return@later
            log?.invoke("5 s: ${device.numbers()} ${mine.numbers}")
            measure(mine)
        }
    }

    private companion object {
        const val MEASURE_MS = 5_000L
    }
}
