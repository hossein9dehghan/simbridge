package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.link.LinkException.Reason
import java.io.InputStream

/** The unauthenticated first byte of every stream connection, sent by the initiator. */
object Preface {
    const val CONTROL: Byte = 0x43
    const val AUDIO: Byte = 0x41

    /** The channel selected by [byte]. */
    fun channel(byte: Byte): Channel = when (byte) {
        CONTROL -> Channel.CONTROL
        AUDIO -> Channel.AUDIO
        else -> throw LinkException(Reason.BAD_PREFACE)
    }

    fun byte(channel: Channel): Byte = when (channel) {
        Channel.CONTROL -> CONTROL
        Channel.AUDIO -> AUDIO
    }
}

/** Blocking reader of `length (4, big-endian) || message` frames with a limit that may change between frames. */
object FrameReader {
    private const val CHUNK = 16 * 1024

    /**
     * Reads one message, or returns null on end of stream at a frame boundary. The length is checked
     * against [maxMessage] before anything is allocated, and memory grows only as bytes arrive.
     */
    fun read(input: InputStream, maxMessage: Int): ByteArray? {
        var length = 0L
        for (i in 0 until 4) {
            val b = input.read()
            if (b < 0) {
                if (i == 0) return null
                throw LinkException(Reason.TRUNCATED)
            }
            length = (length shl 8) or b.toLong()
        }
        if (length == 0L) throw LinkException(Reason.EMPTY_MESSAGE)
        if (length > maxMessage) throw LinkException(Reason.MESSAGE_TOO_LARGE)
        val total = length.toInt()
        var buffer = ByteArray(minOf(total, CHUNK))
        var done = 0
        while (done < total) {
            if (done == buffer.size) buffer = buffer.copyOf(minOf(total.toLong(), 2L * buffer.size).toInt())
            val n = input.read(buffer, done, buffer.size - done)
            if (n < 0) throw LinkException(Reason.TRUNCATED)
            done += n
        }
        return buffer
    }
}
