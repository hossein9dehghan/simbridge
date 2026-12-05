package dev.simbridge.link.audio

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** The plaintext of one record of an audio connection (`audio.md`). */
sealed interface AudioMessage {
    class Start(val codec: Int, val callId: String) : AudioMessage

    /** [index] is unsigned 32 bit. */
    class Media(val index: Long, val frame: ByteArray) : AudioMessage

    data object Stop : AudioMessage

    /** START for a second connection (`audio.md`, "Two ways"). */
    class Join(val codec: Int, val callId: String) : AudioMessage

    /** Whether we send on this connection. */
    class Flow(val on: Boolean) : AudioMessage

    companion object {
        const val START = 1
        const val MEDIA = 2
        const val STOP = 3
        const val JOIN = 4
        const val FLOW = 5

        /** Only sent by us. */
        const val REPORT = 6
        const val MAX_INDEX = 0xffffffffL
        private const val MEDIA_HEADER = 5

        /** Null: broken, the connection must be closed. The size of a frame is the codec's matter. */
        fun parse(bytes: ByteArray): AudioMessage? = when (bytes.firstOrNull()?.toInt()) {
            START -> if (bytes.size in 3..66) text(bytes.copyOfRange(2, bytes.size))?.let { Start(bytes[1].toInt() and 0xff, it) } else null
            MEDIA ->
                if (bytes.size <= MEDIA_HEADER) null
                else Media(ByteBuffer.wrap(bytes, 1, 4).getInt().toLong() and MAX_INDEX, bytes.copyOfRange(MEDIA_HEADER, bytes.size))
            STOP -> if (bytes.size == 1) Stop else null
            JOIN -> if (bytes.size in 3..66) text(bytes.copyOfRange(2, bytes.size))?.let { Join(bytes[1].toInt() and 0xff, it) } else null
            FLOW -> if (bytes.size == 2 && bytes[1] in 0..1) Flow(bytes[1].toInt() == 1) else null
            else -> null
        }

        fun start(codec: Int, callId: String): ByteArray = byteArrayOf(START.toByte(), codec.toByte()) + callId.toByteArray()

        fun media(index: Long, frame: ByteArray): ByteArray =
            ByteBuffer.allocate(MEDIA_HEADER + frame.size).put(MEDIA.toByte()).putInt(index.toInt()).put(frame).array()

        fun stop(): ByteArray = byteArrayOf(STOP.toByte())

        fun join(codec: Int, callId: String): ByteArray = byteArrayOf(JOIN.toByte(), codec.toByte()) + callId.toByteArray()

        fun flow(on: Boolean): ByteArray = byteArrayOf(FLOW.toByte(), if (on) 1 else 0)

        /** Of one connection since it opened; counters modulo 2^32, [lastIndex] is the largest number before the first MEDIA. */
        fun report(lastIndex: Long, received: Long, late: Long): ByteArray =
            ByteBuffer.allocate(13).put(REPORT.toByte()).putInt(lastIndex.toInt()).putInt(received.toInt()).putInt(late.toInt()).array()

        private fun text(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
