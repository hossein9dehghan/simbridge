package dev.simbridge.remote.audio

import dev.simbridge.link.audio.AudioCodec
import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.audio.OpusDecoder
import java.nio.ByteBuffer

/** The PCM of `audio.md`: 16 kHz mono signed 16 bit little-endian, in frames of 20 ms. */
object Pcm {
    const val RATE = 16_000
    const val SAMPLES = 320
    const val BYTES = CallAudioPort.FRAME_BYTES
    const val FRAME_MS = CallAudioPort.FRAME_MS

    /** Never written to. */
    val silence = ByteArray(BYTES)

    fun bytes(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            bytes[i * 2] = s.toByte()
            bytes[i * 2 + 1] = (s shr 8).toByte()
        }
        return bytes
    }

    fun samples(bytes: ByteArray): ShortArray = ShortArray(bytes.size / 2) { ((bytes[it * 2].toInt() and 0xff) or (bytes[it * 2 + 1].toInt() shl 8)).toShort() }
}

/** What the SIM phone says about the sound that came to it on one connection, since that connection opened. The counters are modulo 2^32. */
data class AudioReport(
    /** The index of the newest frame; null before the first. */
    val last: Long?,
    val received: Long,
    /** Came after their turn, whether or not another connection had them in time. */
    val late: Long,
)

/** The rules of one audio connection as this side sees them. Pure. [joins]: a second connection, for sound that another one carries. */
class AudioExchange(val codec: AudioCodec, val callId: String, val joins: Boolean = false) {
    sealed interface Event {
        /** The phone sent the same START: MEDIA may flow. */
        data object Started : Event
        class Media(val index: Long, val frame: ByteArray) : Event
        data object Stopped : Event
        class Reported(val report: AudioReport) : Event
    }

    var isStarted = false
        private set
    private var isStopped = false
    private var last = -1L

    /** The first record to send. */
    fun start(): ByteArray = if (joins) AudioMessage.join(codec.id, callId) else AudioMessage.start(codec.id, callId)

    /** Null: a rule was broken, the connection must be closed. */
    fun receive(bytes: ByteArray): Event? {
        if (isStopped) return null
        if (bytes.firstOrNull()?.toInt() == AudioMessage.REPORT) return if (isStarted) report(bytes)?.let(Event::Reported) else null
        return when (val message = AudioMessage.parse(bytes)) {
            is AudioMessage.Start -> started(message.codec, message.callId, isJoin = false)
            is AudioMessage.Join -> started(message.codec, message.callId, isJoin = true)
            is AudioMessage.Media -> {
                if (!isStarted || message.frame.size !in codec.frameBytes || message.index <= last) return null
                last = message.index
                Event.Media(message.index, message.frame)
            }
            AudioMessage.Stop -> Event.Stopped.also { isStopped = true }
            // FLOW is only this side's to say.
            is AudioMessage.Flow, null -> null
        }
    }

    private fun started(codec: Int, callId: String, isJoin: Boolean): Event? {
        if (isStarted || isJoin != joins || codec != this.codec.id || callId != this.callId) return null
        isStarted = true
        return Event.Started
    }

    private fun report(bytes: ByteArray): AudioReport? {
        if (bytes.size != REPORT_BYTES) return null
        val b = ByteBuffer.wrap(bytes, 1, REPORT_BYTES - 1)
        fun next() = b.getInt().toLong() and AudioMessage.MAX_INDEX
        val last = next()
        return AudioReport(last.takeIf { it != AudioMessage.MAX_INDEX }, next(), next())
    }

    private companion object {
        const val REPORT_BYTES = 13
    }
}

/** The index of outgoing frames: it counts 20 ms steps of media time, also while nothing is sent. Pure. */
class OutgoingIndex {
    private var next = 0L
    private var last: Long? = null

    /** The index of the frame that was captured now, muted or not. Null when the counter is used up (years). */
    fun advance(nowMs: Long): Long? {
        last?.let { if (nowMs - it > PAUSE_MS) next += maxOf(0, (nowMs - it) / Pcm.FRAME_MS - 1) }
        last = nowMs
        return if (next >= AudioMessage.MAX_INDEX) null else next++
    }

    private companion object {
        /** A pause longer than this is real (no microphone), shorter ones are only jitter of the capture. */
        const val PAUSE_MS = 200L
    }
}

/** What a sender keeps while the network is slow: a few frames, the newest ones. It holds sound, not packets: what is dropped was never encoded. Pure. */
class SendQueue {
    class Frame(val index: Long, val pcm: ByteArray)

    private class Kept(val frame: Frame, val isRecent: Boolean)

    private val frames = ArrayDeque<Kept>()
    var dropped = 0
        private set
    val size get() = frames.size

    /** [isRecent]: one of the first of a way that begins. */
    fun add(frame: Frame, isRecent: Boolean = false) {
        frames += Kept(frame, isRecent)
        while (frames.size > if (isRecent || frames.first().isRecent) RECENT else LIMIT) {
            frames.removeFirst()
            dropped++
        }
    }

    fun poll(): Frame? = frames.removeFirstOrNull()?.frame
    fun clear() = frames.clear()

    companion object {
        /** audio.md. */
        const val LIMIT = 5

        /** What a way that begins to carry gets first: the other one may have lost it. */
        const val RECENT = 8
    }
}

/** Encodes frames in order for one connection. One thread at a time. */
internal class Packer(codec: AudioCodec) {
    private val encoder = codec.encoder()
    private var last = -1L

    /** The plaintext of a MEDIA record; null: this frame is skipped. */
    fun pack(frame: SendQueue.Frame): ByteArray? {
        // The other side has stopped concealing, so its decoder remembers nothing that helps.
        if (last >= 0 && frame.index - last > OpusDecoder.LONGEST) encoder.reset()
        last = frame.index
        return encoder.encode(frame.pcm)?.let { AudioMessage.media(frame.index, it) }
    }
}
