package dev.simbridge.link.audio

import dev.simbridge.protocol.link.TransportKind
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** How a 20 ms frame travels. */
interface AudioCodec {
    val id: Int
    val frameBytes: IntRange
    val transports: Set<TransportKind>

    fun encoder(): Encoder
    fun decoder(): Decoder

    companion object {
        /** What this phone can do. */
        val all: List<AudioCodec> get() = if (OpusNative.available) listOf(PcmCodec, OpusCodec) else listOf(PcmCodec)
    }

    /** PCM to wire. One per connection, used by one thread. */
    interface Encoder {
        /** Null: this frame is skipped. */
        fun encode(pcm: ByteArray): ByteArray?

        /** The other side did not hear what came before. */
        fun reset() {}
    }

    interface Decoder {
        /** Null: not a frame of this codec. */
        fun decode(frame: ByteArray): ByteArray?

        /** In place of a frame that is missing. */
        fun conceal(): ByteArray

        /** When nothing arrives any more: the rest of the sound, then null for silence. */
        fun fade(): ByteArray? = null
    }
}

object PcmCodec : AudioCodec {
    override val id = 0
    override val frameBytes = CallAudioPort.FRAME_BYTES..CallAudioPort.FRAME_BYTES
    override val transports = setOf(TransportKind.TCP)

    override fun encoder() = object : AudioCodec.Encoder {
        override fun encode(pcm: ByteArray) = pcm
    }

    override fun decoder() = object : AudioCodec.Decoder {
        private var last = ByteArray(CallAudioPort.FRAME_BYTES)

        override fun decode(frame: ByteArray) = frame.also { last = it }

        /** The last frame again, quieter each time: good enough for one or two. */
        override fun conceal(): ByteArray {
            val from = ByteBuffer.wrap(last).order(ByteOrder.LITTLE_ENDIAN)
            val to = ByteBuffer.allocate(last.size).order(ByteOrder.LITTLE_ENDIAN)
            while (from.hasRemaining()) to.putShort((from.getShort() / 2).toShort())
            last = to.array()
            return last.copyOf()
        }
    }
}
