package dev.simbridge.server

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/**
 * The messages between the app and the shell server. No Android classes: used on both sides and
 * in JVM tests.
 *
 * One frame: u16 magic "SB", u8 frame version, u8 type, u32 request id, u32 payload length, then
 * the payload. Everything is big-endian. Every type has its own payload limit, which is checked
 * before anything is allocated, and an unknown type is an error.
 */
internal object Wire {
    const val MAGIC = 0x5342
    const val FRAME_VERSION = 1

    /** Protocol versions this build speaks; both sides send them in HELLO / HELLO_OK. */
    const val PROTOCOL_MIN = 1
    const val PROTOCOL_MAX = 9

    const val HEADER_BYTES = 12
    const val TOKEN_BYTES = 32
    const val NONCE_BYTES = 32
    const val PROOF_BYTES = 32

    const val HANDSHAKE_TIMEOUT_MS = 5_000L
    /** Once the first byte of a frame is in, the rest must follow within this time. */
    const val FRAME_TIMEOUT_MS = 5_000L
    const val WRITE_TIMEOUT_MS = 5_000L
    /** The app pings more often than this; silence means it is gone or frozen. */
    const val IDLE_TIMEOUT_MS = 90_000L
    const val PING_INTERVAL_MS = 30_000L
    const val REQUEST_TIMEOUT_MS = 10_000L
    const val MAX_REQUESTS_PER_SECOND = 20

    /** AUDIO_IO has its own count; about 50 are normal. */
    const val MAX_AUDIO_PER_SECOND = 150
}

internal enum class MsgType(val code: Int, val payload: IntRange) {
    // Handshake
    HELLO(1, 34..34),
    HELLO_OK(2, 65..65),
    PROOF(3, 32..32),
    READY(4, 0..0),

    // Requests from the app, and their answers
    PING(16, 0..32),
    PONG(17, 0..32),
    STATUS(18, 0..0),
    STATUS_OK(19, 0..1024),
    VERSION(20, 0..0),
    VERSION_OK(21, 0..512),
    GRANT_SECURE_SETTINGS(22, 0..0),
    GRANT_OK(23, 0..0),
    STOP(24, 0..0),
    STOP_OK(25, 0..0),
    GRANT_CALL_CONTROL(26, 0..0),

    // Call audio, see AudioWire
    /** The source; in protocol 2 also flags: 1 = silence this phone, 2 = injection has worked here (older servers do not look at it). */
    AUDIO_START(32, 1..2),
    AUDIO_STARTED(33, 1..1),
    AUDIO_IO(34, 0..AudioWire.MAX_FRAMES * AudioWire.FRAME_BYTES),
    AUDIO_IO_OK(35, AudioWire.HEADER_BYTES..AudioWire.HEADER_BYTES + AudioWire.MAX_FRAMES * (AudioWire.FRAME_BYTES + 1)),
    AUDIO_STOP(36, 0..0),
    AUDIO_STOPPED(37, 0..0),

    /** Protocol 4: a call may be carried soon. Nothing is opened or changed for it. */
    AUDIO_PREPARE(38, 0..0),
    AUDIO_PREPARED(39, 0..0),

    // Internet sharing, protocol 3, see ShareWire. All three are answered at once, with the state.
    SHARE_STATE(40, 0..0),
    /** 1: Android may show the carrier's own question. */
    SHARE_ON(41, 1..1),
    SHARE_OFF(42, 0..0),
    SHARE_STATE_OK(43, 1..512),

    // Protocol 5: the app's own pairing with Wireless debugging once more, see RenewEngine.
    /** The app's public key. */
    RENEW_OPEN(44, 200..1502),
    /** Fields: name, password. */
    RENEW_OPENED(45, 2..256),
    /** 1: it was paired. */
    RENEW_CLOSE(46, 1..1),
    RENEW_CLOSED(47, 0..0),

    // Protocol 6: the call that the iPhone takes, see Silencer.
    /** Silent from now on. Milliseconds since the iPhone asked, unsigned 16 bit. */
    AUDIO_TAKE(48, 2..2),
    AUDIO_TAKEN(49, 0..0),

    /** It changed: 0 = it is not the iPhone's any more, 1 = any change, 2 = it is active now. */
    AUDIO_CALL(50, 1..1),
    AUDIO_CALL_OK(51, 0..0),

    /** Protocol 7: this phone's display goes off, see DarkScreen. */
    SCREEN_OFF(72, 0..0),
    SCREEN_OFF_OK(73, 0..0),

    // Protocol 9: how this phone is kept silent in calls, see SilenceReport. Both are answered with the state.
    SILENCE_STATE(68, 0..0),
    SILENCE_STATE_OK(69, 1..1024),

    /** [SilenceWish], the step, 1 = silent. */
    SILENCE_WISH(70, 3..3),

    /** Numbers about the sound of the last calls. */
    SOUND_NUMBERS(71, 0..0),
    SOUND_NUMBERS_OK(74, 0..8_192),

    // Protocol 8: settings of the phone that the iPhone may change, see ControlEngine. All three are answered at once, with the state.
    CONTROL_STATE(52, 0..0),
    /** Fields: control, value. */
    CONTROL_SET(53, 1..128),
    /** An iPhone is there, also after the change. */
    CONTROL_SEEN(54, 0..0),
    CONTROL_STATE_OK(55, 0..1024),

    // Protocol 9: SimBridge may write messages, see ServerActions.allowMessages. 1 = allow it, 0 = take it back; the answer is what holds then.
    ALLOW_MESSAGES(60, 1..1),
    ALLOW_MESSAGES_OK(61, 1..1),
    // Protocol 9: internet sharing over Bluetooth, and the network modes of the SIMs. All answered at once.
    /** A [BluetoothShare], and for ON 1: Android may show the carrier's own question. Answered with SHARE_STATE_OK. */
    BLUETOOTH_SHARE(76, 1..2),
    NETWORK_MODES(77, 0..0),
    NETWORK_MODES_OK(78, 0..256),

    ERROR(127, 2..202),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): MsgType? = byCode[code]
    }
}

internal enum class ErrorCode(val code: Int) {
    BAD_FRAME(1),
    UNSUPPORTED_VERSION(2),
    AUTH_FAILED(3),
    UNEXPECTED_MESSAGE(4),
    TOO_MANY_REQUESTS(5),
    FAILED(6),
    UNKNOWN(0xffff),
    ;

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

internal class Frame(val type: MsgType, val id: Int, val payload: ByteArray = ByteArray(0)) {
    init {
        require(payload.size in type.payload) { "$type cannot carry ${payload.size} bytes" }
    }

    companion object {
        fun error(id: Int, code: ErrorCode, message: String): Frame {
            val limit = MsgType.ERROR.payload.last - 2
            // Printable ASCII only, so cutting it can never split a character.
            val text = message.map { if (it in ' '..'~') it else '?' }.joinToString("").take(limit)
            return Frame(MsgType.ERROR, id, ByteBuffer.allocate(2 + text.length).putShort(code.code.toShort()).put(text.toByteArray(Charsets.US_ASCII)).array())
        }
    }
}

internal class RemoteError(val code: ErrorCode, message: String) : IOException("$code: $message") {
    companion object {
        fun of(frame: Frame): RemoteError {
            val buf = ByteBuffer.wrap(frame.payload)
            val code = ErrorCode.of(buf.getShort().toInt() and 0xffff)
            val text = String(frame.payload, 2, frame.payload.size - 2, Charsets.US_ASCII)
            return RemoteError(code, text.map { if (it in ' '..'~') it else '?' }.joinToString(""))
        }
    }
}

/** The peer broke the protocol; the connection must be closed. */
internal class WireException(val code: ErrorCode, message: String) : IOException(message)

/** A connected byte stream with timeouts. */
internal interface ByteLink : Closeable {
    /** Returns at least 1 byte, or -1 at the end. Throws [SocketTimeoutException]. */
    fun read(buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int

    /** Writes everything or throws. */
    fun write(bytes: ByteArray, timeoutMs: Long)
}

internal class FrameIo(
    private val link: ByteLink,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : Closeable by link {
    private val writeLock = Any()

    /** Null when the peer closed the stream between two frames. */
    fun read(idleTimeoutMs: Long): Frame? {
        val header = ByteArray(Wire.HEADER_BYTES)
        val first = link.read(header, 0, header.size, idleTimeoutMs)
        if (first < 0) return null
        val deadline = nowMs() + Wire.FRAME_TIMEOUT_MS
        fill(header, first, deadline)
        val buf = ByteBuffer.wrap(header)
        if (buf.getShort().toInt() and 0xffff != Wire.MAGIC) throw WireException(ErrorCode.BAD_FRAME, "bad magic")
        val version = buf.get().toInt() and 0xff
        if (version != Wire.FRAME_VERSION) throw WireException(ErrorCode.UNSUPPORTED_VERSION, "frame version $version")
        val code = buf.get().toInt() and 0xff
        val id = buf.getInt()
        val length = buf.getInt()
        val type = MsgType.of(code) ?: throw WireException(ErrorCode.BAD_FRAME, "unknown type $code")
        if (length !in type.payload) throw WireException(ErrorCode.BAD_FRAME, "$type with $length bytes")
        val payload = ByteArray(length)
        fill(payload, 0, deadline)
        return Frame(type, id, payload)
    }

    fun write(frame: Frame) {
        val buf = ByteBuffer.allocate(Wire.HEADER_BYTES + frame.payload.size)
        buf.putShort(Wire.MAGIC.toShort()).put(Wire.FRAME_VERSION.toByte()).put(frame.type.code.toByte())
        buf.putInt(frame.id).putInt(frame.payload.size).put(frame.payload)
        synchronized(writeLock) { link.write(buf.array(), Wire.WRITE_TIMEOUT_MS) }
    }

    private fun fill(buf: ByteArray, from: Int, deadline: Long) {
        var off = from
        while (off < buf.size) {
            val left = deadline - nowMs()
            if (left <= 0) throw SocketTimeoutException("frame not complete in time")
            val n = link.read(buf, off, buf.size - off, left)
            if (n < 0) throw EOFException("stream ended inside a frame")
            off += n
        }
    }
}

/**
 * Payload of STATUS_OK and VERSION_OK: lines of key=value. Unknown keys are kept, so a newer
 * server can add some; anything malformed is refused.
 */
internal object Fields {
    private const val MAX_FIELDS = 32
    private val KEY = Regex("[a-z][a-z0-9_]{0,31}")
    private val VALUE = Regex("[ -~]{0,128}")

    fun encode(fields: Map<String, String>): ByteArray {
        require(fields.size <= MAX_FIELDS)
        return fields.entries.joinToString("\n") { (k, v) ->
            require(KEY.matches(k)) { "bad key" }
            require(VALUE.matches(v)) { "bad value for $k" }
            "$k=$v"
        }.toByteArray(Charsets.US_ASCII)
    }

    fun decode(payload: ByteArray): Map<String, String> {
        if (payload.isEmpty()) return emptyMap()
        val lines = String(payload, Charsets.ISO_8859_1).split("\n", limit = MAX_FIELDS + 1)
        if (lines.size > MAX_FIELDS) throw WireException(ErrorCode.BAD_FRAME, "too many fields")
        val out = LinkedHashMap<String, String>()
        for (line in lines) {
            val eq = line.indexOf('=')
            if (eq < 0) throw WireException(ErrorCode.BAD_FRAME, "field without =")
            val key = line.substring(0, eq)
            val value = line.substring(eq + 1)
            if (!KEY.matches(key) || !VALUE.matches(value)) throw WireException(ErrorCode.BAD_FRAME, "bad field")
            if (out.put(key, value) != null) throw WireException(ErrorCode.BAD_FRAME, "duplicate field")
        }
        return out
    }
}
