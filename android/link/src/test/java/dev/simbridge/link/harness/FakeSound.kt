package dev.simbridge.link.harness

import dev.simbridge.link.audio.CallAudioPort
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The sound of a phone call without a phone: a frame in each direction every 20 ms. Only levels are kept. */
internal class FakeSound : CallAudioPort {
    enum class Mode {
        /** What the iPhone says comes back, after the jitter buffer. */
        ECHO,

        /** 440 Hz, about -12 dBFS. */
        TONE,
        SILENCE,
    }

    @Volatile var mode = Mode.ECHO
    /** Frames that come at once, as on the test phone (3). */
    @Volatile var pieces = 1
    /** Ten times as fast, to fill buffers: macOS holds 10 s of PCM for a reader that has stopped. */
    @Volatile var fast = false
    @Volatile var sent = 0L
        private set
    @Volatile var received = 0L
        private set
    @Volatile private var lastRms = 0.0
    @Volatile private var current: Stream? = null

    /** dBFS of the last frame from the iPhone. */
    fun level(): Int = if (lastRms < 1) -99 else (20 * log10(lastRms / 32_767)).roundToInt()

    /** As if the shell server had died. */
    fun fail() = current?.close() ?: Unit

    /** What the phone's silence and dark screen were told (`take`, `over`), in order. */
    val silence = java.util.concurrent.CopyOnWriteArrayList<String>()

    override fun take() {
        silence += "take"
    }

    override fun over() {
        silence += "over"
    }

    override fun open(callbacks: CallAudioPort.Callbacks): AutoCloseable = Stream(callbacks).also {
        current = it
        it.start()
    }

    private inner class Stream(private val callbacks: CallAudioPort.Callbacks) : Thread("harness-sound"), AutoCloseable {
        @Volatile private var open = true

        init {
            isDaemon = true
        }

        override fun close() {
            open = false
        }

        override fun run() {
            var index = 0L
            var due = System.nanoTime()
            val held = ArrayList<ByteArray>()
            while (open) {
                val heard = callbacks.nextUplink()
                if (heard != null) {
                    received++
                    lastRms = rms(heard)
                }
                val frame = when (mode) {
                    Mode.ECHO -> heard ?: SILENCE
                    Mode.TONE -> tone(index + held.size)
                    Mode.SILENCE -> SILENCE
                }
                held += frame
                if (held.size >= pieces) {
                    held.forEach { callbacks.onDownlink(index++, it) }
                    sent += held.size
                    held.clear()
                }
                due += if (fast) 2_000_000 else 20_000_000
                val wait = due - System.nanoTime()
                if (wait > 0) sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) else due = System.nanoTime()
            }
            callbacks.onClosed()
        }
    }

    private fun rms(frame: ByteArray): Double {
        val samples = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        for (i in 0 until samples.limit()) sum += samples.get(i).toDouble() * samples.get(i)
        return sqrt(sum / samples.limit())
    }

    companion object {
        private val SILENCE = ByteArray(CallAudioPort.FRAME_BYTES)

        fun tone(index: Long): ByteArray = ByteBuffer.allocate(CallAudioPort.FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until 320) putShort((sin(2 * PI * 440 * (index * 320 + i) / 16_000) * 11_600).toInt().toShort())
        }.array()
    }
}
