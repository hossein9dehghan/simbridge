package dev.simbridge.protocol.crypto

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** Stream-transport framing (L2CAP, sockets): `length (4, big-endian) || record`. */
object Framing {
    private const val LENGTH_SIZE = 4

    /** Returns `length || record`. */
    fun encode(record: ByteArray): ByteArray {
        require(record.size <= Records.MAX_SIZE) { "record too large" }
        val out = ByteArray(LENGTH_SIZE + record.size)
        val n = record.size
        out[0] = (n ushr 24).toByte()
        out[1] = (n ushr 16).toByte()
        out[2] = (n ushr 8).toByte()
        out[3] = n.toByte()
        System.arraycopy(record, 0, out, LENGTH_SIZE, n)
        return out
    }

    /** Writes one frame with a single [OutputStream.write] call and flushes. */
    fun write(output: OutputStream, record: ByteArray) {
        output.write(encode(record))
        output.flush()
    }

    /**
     * Reads one frame's payload. Returns null on end of stream at a frame boundary.
     * @throws EOFException if the stream ends inside a frame.
     * @throws RecordException with [RecordException.Reason.MALFORMED] if the length exceeds [Records.MAX_SIZE].
     */
    fun read(input: InputStream): ByteArray? {
        val header = ByteArray(LENGTH_SIZE)
        val first = input.read()
        if (first < 0) return null
        header[0] = first.toByte()
        readFully(input, header, 1, LENGTH_SIZE - 1)
        val length = ((header[0].toInt() and 0xff) shl 24) or ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
        if (length < 0 || length > Records.MAX_SIZE) throw RecordException(RecordException.Reason.MALFORMED)
        val payload = ByteArray(length)
        readFully(input, payload, 0, length)
        return payload
    }

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val n = input.read(buffer, offset + done, length - done)
            if (n < 0) throw EOFException("stream ended inside a frame")
            done += n
        }
    }
}
