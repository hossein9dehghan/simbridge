package dev.simbridge.server

import dev.simbridge.link.audio.PhoneSilence
import java.nio.ByteBuffer

/**
 * Call audio on the private socket: PCM, 16 kHz mono 16 bit little-endian, in 20 ms frames. The app asks with AUDIO_IO
 * over and over, giving frames to inject; the answer comes as soon as a captured frame is there, or after
 * [AudioEngine.WAIT_MS]. No AUDIO_IO for [AudioEngine.SILENT_MS] ends it.
 */
internal object AudioWire {
    const val FRAME_BYTES = 640
    const val MAX_FRAMES = 5
    const val HEADER_BYTES = 6

    /** 42 dB. */
    const val MAX_DOUBLED = 7

    private fun halved(frame: ByteArray, times: Int): ByteArray {
        if (times == 0) return frame
        val out = ByteArray(frame.size)
        for (i in 0 until frame.size / 2) {
            val sample = ((frame[2 * i].toInt() and 0xff) or (frame[2 * i + 1].toInt() shl 8)) shr times
            out[2 * i] = sample.toByte()
            out[2 * i + 1] = (sample shr 8).toByte()
        }
        return out
    }

    fun join(frames: List<ByteArray>): ByteArray {
        require(frames.size <= MAX_FRAMES && frames.all { it.size == FRAME_BYTES })
        val out = ByteArray(frames.size * FRAME_BYTES)
        frames.forEachIndexed { i, f -> f.copyInto(out, i * FRAME_BYTES) }
        return out
    }

    /** Null: not a whole number of frames. */
    fun split(bytes: ByteArray, from: Int): List<ByteArray>? {
        val size = bytes.size - from
        if (size % FRAME_BYTES != 0 || size / FRAME_BYTES > MAX_FRAMES) return null
        return List(size / FRAME_BYTES) { bytes.copyOfRange(from + it * FRAME_BYTES, from + (it + 1) * FRAME_BYTES) }
    }

    /**
     * [index] is the one of the first captured frame, unsigned 32 bit; a gap means lost frames. [queued]: frames that still
     * wait to be injected. [ended]: the call is over or audio failed; nothing follows until the next AUDIO_START.
     * [silence] is in protocol 2 only. [doubled], protocol 6: how often each frame was doubled; an older app gets them as they were.
     */
    class Answer(
        val index: Long, val queued: Int, val ended: Boolean, val frames: List<ByteArray>, val silence: PhoneSilence = PhoneSilence.NONE,
        val doubled: List<Int> = frames.map { 0 },
    ) {
        init {
            require(doubled.size == frames.size && doubled.all { it in 0..MAX_DOUBLED })
        }

        fun encode(protocol: Int = Wire.PROTOCOL_MAX): ByteArray {
            val wide = protocol >= 6
            val plain = if (wide) frames else frames.mapIndexed { i, f -> halved(f, doubled[i]) }
            val out = ByteBuffer.allocate(HEADER_BYTES + frames.size * (FRAME_BYTES + if (wide) 1 else 0))
                .putInt(index.toInt()).put(queued.toByte()).put(flags(protocol).toByte()).put(join(plain))
            if (wide) doubled.forEach { out.put(it.toByte()) }
            return out.array()
        }

        private fun flags(protocol: Int): Int {
            val basic = if (ended) ENDED else 0
            if (protocol < 2) return basic
            return basic or (if (silence.mic) MIC else 0) or (if (silence.ear) EAR else 0) or (if (silence.takenBack) TAKEN_BACK else 0)
        }

        companion object {
            private const val ENDED = 1
            private const val MIC = 2
            private const val EAR = 4
            private const val TAKEN_BACK = 8

            fun decode(payload: ByteArray, protocol: Int = Wire.PROTOCOL_MAX): Answer? {
                if (payload.size < HEADER_BYTES) return null
                val count = if (protocol >= 6) (payload.size - HEADER_BYTES) / (FRAME_BYTES + 1) else 0
                if (protocol >= 6 && (payload.size - HEADER_BYTES) % (FRAME_BYTES + 1) != 0) return null
                val doubled = List(count) { payload[payload.size - count + it].toInt() }
                if (doubled.any { it !in 0..MAX_DOUBLED }) return null
                val buf = ByteBuffer.wrap(payload)
                val index = buf.getInt().toLong() and 0xffffffffL
                val queued = buf.get().toInt() and 0xff
                val flags = buf.get().toInt()
                if (flags !in 0..15) return null
                val silence = PhoneSilence(flags and MIC != 0, flags and EAR != 0, flags and TAKEN_BACK != 0)
                val frames = split(payload.copyOf(payload.size - count), HEADER_BYTES) ?: return null
                return Answer(index, queued, flags and ENDED != 0, frames, silence, if (protocol >= 6) doubled else frames.map { 0 })
            }
        }
    }
}

/** Where the other party is heard, as a byte of AUDIO_START. */
internal enum class AudioSource(val code: Int, val short: String) {
    VOICE_DOWNLINK(1, "downlink"),
    VOICE_CALL(2, "call"),
    VOICE_UPLINK(3, "uplink"),

    /** AudioManager.getCallDownlinkExtractionAudioRecord, Android 13. */
    DOWNLINK_EXTRACTION(4, "extraction"),
    ;

    companion object {
        val DEFAULT = VOICE_DOWNLINK
        fun named(short: String) = entries.firstOrNull { it.short == short }
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** The app's side of the messages. */
internal interface AudioRequests {
    /** Returns the [CallAudioDevices.Injection.method]; throws when the server refuses. */
    fun audioStart(source: AudioSource, silent: Boolean, expected: Boolean): Int
    fun audioIo(frames: List<ByteArray>): AudioWire.Answer
    fun audioStop()
}
