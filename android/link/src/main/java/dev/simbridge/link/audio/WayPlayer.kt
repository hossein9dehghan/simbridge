package dev.simbridge.link.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap

/**
 * Turns what comes out of the [JitterBuffer] into sound. Each way has its own decoder, because an Opus packet builds on the one before it
 * on the same way; a change of way is faded over, so that it makes no click. Used by one thread.
 */
internal class WayPlayer(private val onUndecodable: () -> Unit) {
    private val decoders = IdentityHashMap<Any, AudioCodec.Decoder>()
    private var current: Any? = null

    /** Null: silence. [decoder] makes the decoder of a way. */
    fun play(out: JitterBuffer.Out, decoder: (Any) -> AudioCodec.Decoder): ByteArray? = when (out) {
        is JitterBuffer.Out.Frame -> frame(out, decoder)
        JitterBuffer.Out.Conceal -> decoders[current]?.conceal() ?: ByteArray(CallAudioPort.FRAME_BYTES)
        JitterBuffer.Out.Nothing -> decoders[current]?.fade()
    }

    private fun frame(out: JitterBuffer.Out.Frame, decoder: (Any) -> AudioCodec.Decoder): ByteArray {
        // Every copy is decoded: the other way may be the only one a moment later.
        val sounds = out.copies.mapNotNull { copy ->
            val way = checkNotNull(copy.way)
            val sound = decoders.getOrPut(way) { decoder(way) }.decode(copy.bytes)
            if (sound == null) onUndecodable()
            sound?.let { way to it }
        }
        val before = current
        val old = decoders[before]
        // No change without a need.
        sounds.firstOrNull { it.first === before }?.let { return it.second }
        val (way, sound) = sounds.firstOrNull() ?: return old?.conceal() ?: ByteArray(CallAudioPort.FRAME_BYTES)
        current = way
        // What is not played any more needs no memory. If it comes back, it starts anew.
        if (decoders.size > MOST) decoders.keys.removeIf { it !== way }
        return if (old == null) sound else fade(old.conceal(), sound)
    }

    companion object {
        private const val MOST = 4

        /** 10 ms. */
        private const val SAMPLES = 160

        fun fade(from: ByteArray, to: ByteArray): ByteArray {
            val a = ByteBuffer.wrap(from).order(ByteOrder.LITTLE_ENDIAN)
            val b = ByteBuffer.wrap(to).order(ByteOrder.LITTLE_ENDIAN)
            val mixed = to.copyOf()
            val m = ByteBuffer.wrap(mixed).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until SAMPLES) {
                val old = a.getShort(i * 2)
                val new = b.getShort(i * 2)
                m.putShort(i * 2, (old + (new - old) * (i + 1) / (SAMPLES + 1)).toShort())
            }
            return mixed
        }
    }
}
