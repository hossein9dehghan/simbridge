package dev.simbridge.link.audio

import dev.simbridge.protocol.link.TransportKind
import java.nio.ByteBuffer

/** `sb_opus_jni.c`. States are direct buffers of [encoderBytes] or [decoderBytes]; one thread at a time per state. */
object OpusNative {
    /** False where the library is not packaged (another processor): then Opus is not offered. */
    val available: Boolean = try {
        System.loadLibrary("simbridge_opus")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    @JvmStatic
    external fun encoderBytes(): Int

    @JvmStatic
    external fun decoderBytes(): Int

    /** Also makes a state. 0 when done; all functions are negative when they refuse. */
    @JvmStatic
    external fun encoderReset(state: ByteBuffer?): Int

    @JvmStatic
    external fun decoderReset(state: ByteBuffer?): Int

    /** [pcm] 640 bytes, [packet] 1275 bytes. The length of the packet. */
    @JvmStatic
    external fun encode(state: ByteBuffer?, pcm: ByteArray?, packet: ByteArray?): Int

    /** [packet] 1 to 1275 bytes, or null for one that never arrived; [pcm] 640 bytes. 320 when done. */
    @JvmStatic
    external fun decode(state: ByteBuffer?, packet: ByteArray?, pcm: ByteArray?): Int
}

/** Codec `0x01`, libopus as `audio.md` sets it. Only over BLE in version 1. */
object OpusCodec : AudioCodec {
    const val MAX_PACKET = 1275

    override val id = 1
    override val frameBytes = 1..MAX_PACKET
    override val transports = setOf(TransportKind.L2CAP)

    override fun encoder(): AudioCodec.Encoder = OpusEncoder()
    override fun decoder(): AudioCodec.Decoder = OpusDecoder()
}

class OpusEncoder : AudioCodec.Encoder {
    private val state = ByteBuffer.allocateDirect(OpusNative.encoderBytes())
    private val packet = ByteArray(OpusCodec.MAX_PACKET)

    init {
        check(OpusNative.encoderReset(state) == 0)
    }

    @Synchronized
    override fun encode(pcm: ByteArray): ByteArray? {
        val length = OpusNative.encode(state, pcm, packet)
        return if (length in OpusCodec.frameBytes) packet.copyOf(length) else null
    }

    @Synchronized
    override fun reset() {
        OpusNative.encoderReset(state)
    }
}

/** Whatever the other side sends: what is no packet of 20 ms is refused, and concealed by the caller. */
class OpusDecoder : AudioCodec.Decoder {
    private val state = ByteBuffer.allocateDirect(OpusNative.decoderBytes())
    private var heard = false
    private var concealed = 0

    init {
        check(OpusNative.decoderReset(state) == 0)
    }

    @Synchronized
    override fun decode(frame: ByteArray): ByteArray? {
        val pcm = ByteArray(CallAudioPort.FRAME_BYTES)
        if (OpusNative.decode(state, frame, pcm) < 0) return null
        heard = true
        concealed = 0
        return pcm
    }

    @Synchronized
    override fun conceal(): ByteArray = fade() ?: ByteArray(CallAudioPort.FRAME_BYTES)

    @Synchronized
    override fun fade(): ByteArray? {
        if (!heard || concealed >= LONGEST) return null
        concealed++
        return ByteArray(CallAudioPort.FRAME_BYTES).takeIf { OpusNative.decode(state, null, it) > 0 }
    }

    companion object {
        /** 200 ms: libopus has faded to silence by then. The iPhone does the same. */
        const val LONGEST = 10
    }
}
