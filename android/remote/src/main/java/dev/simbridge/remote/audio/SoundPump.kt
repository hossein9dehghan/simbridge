package dev.simbridge.remote.audio

import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.tanh

/**
 * Makes the voice as loud as the phone line needs it: faint speech up to 8 dB louder. The gain gives way at once to what is loud, comes back slowly, and only its
 * first moment is bent, so that nothing is ever cut off. The same as on the iPhone. One thread.
 */
class VoiceGain {
    var gain = MOST
        private set

    fun raised(frame: ShortArray): ShortArray {
        val peak = (frame.maxOfOrNull { abs(it.toInt()) } ?: 0) / 32_768f
        val wanted = if (peak > 0) minOf(MOST, TARGET / peak) else MOST
        val from = gain
        gain = if (wanted < from) wanted else minOf(wanted, from * RISE)
        val to = gain
        return ShortArray(frame.size) { i ->
            val loud = frame[i] / 32_768f * if (i < RAMP) from + (to - from) * i / RAMP else to
            (Bend.of(loud) * 32_767).toInt().toShort()
        }
    }

    private companion object {
        const val MOST = 2.5f // 8 dB

        /** Where loud speech is brought to: -6 dBFS. */
        const val TARGET = 0.5f

        /** About 4 dB in a second. */
        const val RISE = 1.01f

        /** Samples in which it gives way. */
        const val RAMP = 40
    }
}

/** The other party's voice comes with its peaks at about -6 dBFS and is faint in the earpiece: 4 dB more. What is loud is bent for it, never cut. */
object EarGain {
    private const val GAIN = 1.6f

    fun raised(frame: ShortArray): ShortArray = ShortArray(frame.size) { (Bend.of(frame[it] / 32_768f * GAIN) * 32_767).toInt().toShort() }
}

/** Nothing happens up to -4 dBFS; beyond it less and less, and full scale is never reached. */
private object Bend {
    private const val KNEE = 0.6f

    fun of(sample: Float): Float {
        val size = abs(sample)
        if (size <= KNEE) return sample
        val bent = KNEE + (1 - KNEE) * tanh((size - KNEE) / (1 - KNEE))
        return if (sample < 0) -bent else bent
    }
}

/**
 * When sound that stands still is started again. Starting it can itself move the route, which can make it stand still: so each further start waits longer,
 * until it has run for a while or the user has another accessory. Pure.
 */
class RestartGate {
    private var wait = FIRST
    private var last: Long? = null
    private var quietUntil = Long.MIN_VALUE

    /** The hardware stands still. True: start it again now. */
    fun mayRestart(now: Long): Boolean {
        if (now < quietUntil) return false
        last?.let {
            if (now - it >= maxOf(STEADY, wait * 2)) wait = FIRST else if (now - it < wait) return false else wait = minOf(wait * 2, MOST)
        }
        last = now
        return true
    }

    /** Another accessory, or none. [isOurs]: our own start moved it, which must not open the gate again. */
    fun routeChanged(now: Long, isOurs: Boolean) {
        quietUntil = now + SETTLE
        if (isOurs) return
        wait = FIRST
        last = null
    }

    companion object {
        const val FIRST = 2_000L
        const val MOST = 32_000L

        /** A start that held for so long was a good one. */
        const val STEADY = 30_000L

        /** A new way needs a moment before it gives sound: Bluetooth opens its voice link first. */
        const val SETTLE = 3_000L
    }
}

/** This phone's microphone and speaker, opened. Reading and writing wait for the hardware, each on a thread of its own. */
interface SoundHardware {
    interface Microphone : AutoCloseable {
        /** Fills [frame]; false: it is broken. */
        fun read(frame: ShortArray): Boolean
    }

    interface Speaker : AutoCloseable {
        /** All of [frame]; false: it is broken. */
        fun write(frame: ShortArray): Boolean
    }

    /** Null: it could not be opened. */
    fun microphone(): Microphone?
    fun speaker(): Speaker?
}

/**
 * Between the hardware and the call: one thread reads the microphone and sends, one fetches and plays. The speaker's own clock drives the playing.
 * [onStall]: the microphone or the speaker has stood still for [STALL_MS], or is broken; again after each more of it. Comes on one of the threads.
 */
class SoundPump(
    private val microphone: SoundHardware.Microphone?,
    private val speaker: SoundHardware.Speaker,
    sound: CallSound?,
    @Volatile var isMuted: Boolean,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onStall: () -> Unit = {},
) {
    @Volatile
    private var sound: CallSound? = sound

    @Volatile
    private var isStopped = false
    private val captured = AtomicInteger()
    private val played = AtomicInteger()
    private val muted = AtomicInteger()
    private val loudest = AtomicInteger()
    private val voice = VoiceGain()

    /** Counts, times and one peak since the last call, for the debug log. */
    fun takeNumbers(): String = "microphone=${captured.get()} muted=${muted.getAndSet(0)} peak=${loudest.getAndSet(0)} speaker=${played.get()}"

    fun start() {
        if (microphone != null) thread("simbridge-microphone") { captureLoop(microphone) }
        thread("simbridge-speaker") { playLoop() }
        thread("simbridge-sound-watch") { watchLoop() }
    }

    private fun thread(name: String, body: () -> Unit) = Thread({
        try {
            body()
        } catch (_: RuntimeException) {
            // Nothing about sound may be logged. The watch notices.
        }
    }, name).apply {
        isDaemon = true
        priority = Thread.MAX_PRIORITY
        start()
    }

    /** From now on this one, or for a moment none: silence, and nothing is sent. */
    fun use(new: CallSound?) {
        sound = new
    }

    /** The hardware is closed here, which ends the threads. */
    fun stop() {
        isStopped = true
        microphone?.close()
        speaker.close()
    }

    private fun captureLoop(microphone: SoundHardware.Microphone) {
        val frame = ShortArray(Pcm.SAMPLES)
        while (!isStopped) {
            if (!microphone.read(frame)) {
                if (!isStopped) pause()
                continue
            }
            if (isStopped) return
            captured.incrementAndGet()
            val off = isMuted
            if (off) muted.incrementAndGet()
            val raised = voice.raised(frame)
            loudest.accumulateAndGet(raised.maxOf { abs(it.toInt()) }, ::maxOf)
            sound?.send(Pcm.bytes(raised), off)
        }
    }

    private fun playLoop() {
        while (!isStopped) {
            val frame = Pcm.samples(sound?.playout() ?: Pcm.silence)
            if (speaker.write(EarGain.raised(frame))) played.incrementAndGet() else if (!isStopped) pause()
        }
    }

    /** Broken: the watch starts everything again. Until then not a busy loop. */
    private fun pause() {
        try {
            Thread.sleep(20)
        } catch (_: InterruptedException) {
        }
    }

    private fun watchLoop() {
        val watch = StallWatch(STALL_MS)
        while (!isStopped) {
            try {
                Thread.sleep(LOOK_MS)
            } catch (_: InterruptedException) {
                return
            }
            if (!isStopped && watch.look(if (microphone == null) null else captured.get(), played.get(), nowMs())) onStall()
        }
    }

    companion object {
        const val STALL_MS = 2_000L
        private const val LOOK_MS = 200L
    }
}

/** Whether something that counts has stood still. Hardware can look as if it ran and give nothing, and nothing says so. Pure. */
class StallWatch(private val stallMs: Long) {
    private var microphone = -1
    private var speaker = -1
    private var microphoneSince: Long? = null
    private var speakerSince: Long? = null

    /** [microphone] null: not used. True: for [stallMs] now; again after as long once more. */
    fun look(microphone: Int?, speaker: Int, now: Long): Boolean {
        if (microphone == null || microphone != this.microphone || microphoneSince == null) {
            this.microphone = microphone ?: -1
            microphoneSince = now
        }
        if (speaker != this.speaker || speakerSince == null) {
            this.speaker = speaker
            speakerSince = now
        }
        if (now - microphoneSince!! < stallMs && now - speakerSince!! < stallMs) return false
        microphoneSince = now
        speakerSince = now
        return true
    }
}
