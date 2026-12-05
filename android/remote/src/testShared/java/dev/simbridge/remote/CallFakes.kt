package dev.simbridge.remote

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.audio.CallSound
import dev.simbridge.remote.audio.Pcm
import dev.simbridge.remote.audio.SoundDevice
import dev.simbridge.remote.audio.SoundHardware
import dev.simbridge.remote.audio.SoundNumbersOf
import dev.simbridge.remote.call.CallEnd
import dev.simbridge.remote.call.CallSystem
import dev.simbridge.remote.call.ShownState
import dev.simbridge.remote.call.SoundOutput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/**
 * What Telecom would show. [shown] must be empty when every call is over: anything left is a ghost call. As Telecom it gives the sound to a call that talks or is
 * dialled. Ids come from Telecom's thread in real life; here [run] says where the events go.
 */
class FakeCallSystem(private val run: (() -> Unit) -> Unit = { it() }) : CallSystem {
    override lateinit var events: CallSystem.Events
    val shown = LinkedHashMap<String, ShownState>()
    val log = CopyOnWriteArrayList<String>()
    val ids = CopyOnWriteArrayList<String>()
    val ends = CopyOnWriteArrayList<CallEnd>()

    @Volatile
    var refuses = false

    /** Nothing comes from Telecom at all. */
    var isDead = false
    private var sound = false

    private fun tell(event: CallSystem.Events.() -> Unit) {
        if (!isDead) run { events.event() }
    }

    private fun add(id: String, state: ShownState, text: String) {
        log += text
        ids += id
        if (refuses) return tell { onRefused(id) }
        shown[id] = state
        tell { onStarted(id) }
        soundChanged()
    }

    override fun ring(id: String, number: String, name: String?) = add(id, ShownState.RINGING, "ring $number ${name ?: "-"}")
    override fun start(id: String, number: String, name: String?) = add(id, ShownState.DIALING, "start $number")
    override fun update(id: String, number: String, name: String?) {
        log += "update $number ${name ?: "-"}"
    }

    override fun show(id: String, state: ShownState) {
        log += "show $state"
        if (id in shown) shown[id] = state
        soundChanged()
    }

    override fun end(id: String, why: CallEnd) {
        ends += why
        if (shown.remove(id) != null) log += "end $why"
        soundChanged()
    }

    override fun select(output: SoundOutput) {
        log += "select ${output.kind}"
    }

    private fun soundChanged() {
        val wanted = shown.values.any { it == ShownState.ACTIVE || it == ShownState.DIALING }
        if (wanted == sound) return
        sound = wanted
        tell { onSound(wanted) }
    }

    val last: String get() = ids.last()
}

/** Sound that goes nowhere. */
class FakeCallSound(override val way: TransportKind = TransportKind.TCP) : CallSound {
    val sent = AtomicInteger()
    val muted = AtomicInteger()
    val asked = AtomicInteger()
    var stopped = false
    override var isEnded = false
    override val numbers get() = SoundNumbersOf(way, sent.get(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    override var onEnded: (Boolean) -> Unit = {}

    override fun send(frame: ByteArray, isMuted: Boolean) {
        (if (isMuted) muted else sent).incrementAndGet()
    }

    override fun playout(): ByteArray {
        asked.incrementAndGet()
        return Pcm.silence
    }

    override fun stop() {
        stopped = true
        isEnded = true
    }

    /** As the phone's STOP, or as a connection that broke. */
    fun end(byPhone: Boolean) {
        isEnded = true
        onEnded(byPhone)
    }
}

/** The hardware as [dev.simbridge.remote.audio.CallAudio] sees it. */
class FakeSoundDevice : SoundDevice {
    override lateinit var events: SoundDevice.Events
    override var mayRecord = true
    var fails = false

    /** Null: it does not run. */
    var runs: Boolean? = null
    var sound: CallSound? = null
    var isMuted = true
        private set
    var starts = 0

    override fun start(sound: CallSound, usesMicrophone: Boolean, isMuted: Boolean) {
        starts++
        this.sound = sound
        this.isMuted = isMuted
        runs = usesMicrophone
        if (fails) events.onFailed() else events.onStarted(usesMicrophone)
    }

    override fun replace(sound: CallSound?) {
        this.sound = sound
    }

    override fun stop() {
        runs = null
        sound = null
    }

    override fun setMuted(on: Boolean) {
        isMuted = on
    }

    override fun routeChanged() = Unit
}

/** A microphone that says a tone and a speaker that listens, in real time: a frame every 20 ms. */
class ToneHardware(private val hertz: Int = 440) : SoundHardware {
    @Volatile
    var refusesMicrophone = false

    /** The hardware stands still, and says nothing of it. */
    @Volatile
    var stands = false
    val opened = AtomicInteger()

    /** Of the last frame that was played. */
    @Volatile
    var level = 0
        private set
    val heard = AtomicInteger()

    private open inner class Clock {
        private var due = System.nanoTime()

        @Volatile
        var closed = false

        fun tick(): Boolean {
            due += 20_000_000
            val wait = due - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) else due = System.nanoTime()
            while (stands && !closed) Thread.sleep(5)
            return !closed
        }
    }

    override fun microphone(): SoundHardware.Microphone? {
        if (refusesMicrophone) return null
        val clock = Clock()
        var at = 0L
        return object : SoundHardware.Microphone {
            override fun read(frame: ShortArray): Boolean {
                if (!clock.tick()) return false
                for (i in frame.indices) frame[i] = (sin(2 * PI * hertz * (at++) / Pcm.RATE) * 6_000).toInt().toShort()
                return true
            }

            override fun close() {
                clock.closed = true
            }
        }
    }

    override fun speaker(): SoundHardware.Speaker {
        opened.incrementAndGet()
        val clock = Clock()
        return object : SoundHardware.Speaker {
            override fun write(frame: ShortArray): Boolean {
                if (!clock.tick()) return false
                level = frame.maxOf { kotlin.math.abs(it.toInt()) }
                if (level > 1_000) heard.incrementAndGet()
                return true
            }

            override fun close() {
                clock.closed = true
            }
        }
    }
}
