package dev.simbridge.server

import dev.simbridge.protocol.v1.ControlItem.Control
import java.io.Closeable
import java.io.IOException

/**
 * The app side of one connection, after the app has verified the server's UID. Blocking; one
 * request at a time.
 */
internal class ClientSession private constructor(private val io: FrameIo, val protocol: Int) : Closeable by io, AudioRequests, ShareRequests, ControlRequests, SilenceRequests {
    private var nextId = 1

    fun ping() {
        val payload = Handshake.randomBytes(16)
        val pong = request(Frame(MsgType.PING, id(), payload), MsgType.PONG)
        if (!pong.payload.contentEquals(payload)) throw WireException(ErrorCode.BAD_FRAME, "PONG does not match")
    }

    fun status(): Map<String, String> = Fields.decode(request(Frame(MsgType.STATUS, id()), MsgType.STATUS_OK).payload)

    fun version(): Map<String, String> = Fields.decode(request(Frame(MsgType.VERSION, id()), MsgType.VERSION_OK).payload)

    /** Only from the user's own button press. */
    fun grantSecureSettings() {
        request(Frame(MsgType.GRANT_SECURE_SETTINGS, id()), MsgType.GRANT_OK)
    }

    /** Only from the user's own button press. */
    fun grantCallControl() {
        request(Frame(MsgType.GRANT_CALL_CONTROL, id()), MsgType.GRANT_OK)
    }

    /** [silent] does nothing with an older server. */
    override fun audioStart(source: AudioSource, silent: Boolean, expected: Boolean): Int {
        val more = if (protocol >= 2) byteArrayOf(((if (silent) 1 else 0) or (if (expected) 2 else 0)).toByte()) else byteArrayOf()
        return request(Frame(MsgType.AUDIO_START, id(), byteArrayOf(source.code.toByte()) + more), MsgType.AUDIO_STARTED).payload[0].toInt()
    }

    override fun audioIo(frames: List<ByteArray>): AudioWire.Answer =
        AudioWire.Answer.decode(request(Frame(MsgType.AUDIO_IO, id(), AudioWire.join(frames)), MsgType.AUDIO_IO_OK).payload, protocol)
            ?: throw WireException(ErrorCode.BAD_FRAME, "not whole audio frames")

    override fun audioStop() {
        request(Frame(MsgType.AUDIO_STOP, id()), MsgType.AUDIO_STOPPED)
    }

    /** Does nothing with an older server, which would end the connection. */
    fun audioPrepare() {
        if (protocol >= 4) request(Frame(MsgType.AUDIO_PREPARE, id()), MsgType.AUDIO_PREPARED)
    }

    /** The iPhone takes a call; it asked [agoMs] ago. Does nothing with an older server, where the silence begins with the sound. */
    fun audioTake(agoMs: Long) {
        val ago = agoMs.coerceIn(0, 0xffff).toInt()
        if (protocol >= 6) request(Frame(MsgType.AUDIO_TAKE, id(), byteArrayOf((ago shr 8).toByte(), ago.toByte())), MsgType.AUDIO_TAKEN)
    }

    /** News of that call; null: it is not the iPhone's any more. */
    fun audioCall(active: Boolean?) {
        val code: Byte = if (active == null) 0 else if (active) 2 else 1
        if (protocol >= 6) request(Frame(MsgType.AUDIO_CALL, id(), byteArrayOf(code)), MsgType.AUDIO_CALL_OK)
    }

    /** An older server does not know how and ends the connection when asked. */
    val canDarken: Boolean get() = protocol >= 7

    fun screenOff() {
        check(canDarken) { "not in this version" }
        request(Frame(MsgType.SCREEN_OFF, id()), MsgType.SCREEN_OFF_OK)
    }

    /** An older server has nothing to say about it and ends the connection when asked. */
    val canSilenceTest: Boolean get() = protocol >= 9

    override fun silenceState() = silence(Frame(MsgType.SILENCE_STATE, id()))

    override fun silenceWish(wish: SilenceWish, step: SilenceReport.TestStep, silent: Boolean) =
        silence(Frame(MsgType.SILENCE_WISH, id(), byteArrayOf(wish.code.toByte(), step.ordinal.toByte(), if (silent) 1 else 0)))

    private fun silence(frame: Frame): SilenceReport {
        check(canSilenceTest) { "not in this version" }
        return SilenceReport.decode(request(frame, MsgType.SILENCE_STATE_OK).payload)
    }

    fun soundNumbers(): String {
        check(canSilenceTest) { "not in this version" }
        return String(request(Frame(MsgType.SOUND_NUMBERS, id()), MsgType.SOUND_NUMBERS_OK).payload, Charsets.US_ASCII)
    }

    /** An older server has no internet sharing and ends the connection when asked. */
    val canShare: Boolean get() = protocol >= 3

    override fun shareState() = share(Frame(MsgType.SHARE_STATE, id()))

    override fun shareOn(ui: Boolean) = share(Frame(MsgType.SHARE_ON, id(), byteArrayOf(if (ui) 1 else 0)))

    override fun shareOff() = share(Frame(MsgType.SHARE_OFF, id()))

    /** An older server shares over Wi-Fi only and ends the connection when asked. */
    val canShareBluetooth: Boolean get() = protocol >= 9

    /** The same over Bluetooth. */
    val bluetoothShare = object : ShareRequests {
        override fun shareState() = ask(BluetoothShare.STATE)
        override fun shareOn(ui: Boolean) = ask(BluetoothShare.ON, if (ui) 1 else 0)
        override fun shareOff() = ask(BluetoothShare.OFF)
        override fun shareSeen() = ask(BluetoothShare.SEEN)

        private fun ask(action: BluetoothShare, vararg more: Byte): ShareReport {
            check(canShareBluetooth) { "not in this version" }
            return share(Frame(MsgType.BLUETOOTH_SHARE, id(), byteArrayOf(action.ordinal.toByte(), *more)))
        }
    }

    /** An older server does not know how and ends the connection when asked. */
    val canRenew: Boolean get() = protocol >= 5

    /** Throws [RemoteError] with one of [RenewEngine]'s words. */
    fun renewOpen(key: String): RenewTicket {
        check(canRenew) { "not in this version" }
        val fields = Fields.decode(request(Frame(MsgType.RENEW_OPEN, id(), key.toByteArray(Charsets.US_ASCII)), MsgType.RENEW_OPENED).payload)
        return RenewTicket(fields["name"] ?: throw WireException(ErrorCode.BAD_FRAME, "no name"), fields["password"] ?: throw WireException(ErrorCode.BAD_FRAME, "no password"))
    }

    fun renewClose(paired: Boolean) {
        check(canRenew) { "not in this version" }
        request(Frame(MsgType.RENEW_CLOSE, id(), byteArrayOf(if (paired) 1 else 0)), MsgType.RENEW_CLOSED)
    }

    private fun share(frame: Frame): ShareReport {
        check(canShare) { "not in this version" }
        return ShareReport.decode(request(frame, MsgType.SHARE_STATE_OK).payload)
    }

    /** An older server cannot change settings and ends the connection when asked. */
    val canControl: Boolean get() = protocol >= 8

    override fun controlState() = control(Frame(MsgType.CONTROL_STATE, id()))

    override fun controlSet(control: Control, value: Int) = control(Frame(MsgType.CONTROL_SET, id(), ControlReport.wish(control, value)))

    override fun controlSeen() = control(Frame(MsgType.CONTROL_SEEN, id()))

    /** An older server does not know it and ends the connection when asked. */
    override fun networkModes() =
        if (protocol < 9) null else ControlReport.decodeModes(request(Frame(MsgType.NETWORK_MODES, id()), MsgType.NETWORK_MODES_OK).payload)

    private fun control(frame: Frame): ControlReport {
        check(canControl) { "not in this version" }
        return ControlReport.decode(request(frame, MsgType.CONTROL_STATE_OK).payload)
    }

    /** An older server does not know how and ends the connection when asked. */
    val canAllowMessages: Boolean get() = protocol >= 9

    /** Only as the user's switch says. True: allowed now. */
    fun allowMessages(on: Boolean): Boolean {
        check(canAllowMessages) { "not in this version" }
        return request(Frame(MsgType.ALLOW_MESSAGES, id(), byteArrayOf(if (on) 1 else 0)), MsgType.ALLOW_MESSAGES_OK).payload[0].toInt() == 1
    }

    fun stop() {
        request(Frame(MsgType.STOP, id()), MsgType.STOP_OK)
    }

    private fun id() = nextId++

    @Synchronized
    private fun request(frame: Frame, answer: MsgType): Frame = exchange(io, frame, answer, Wire.REQUEST_TIMEOUT_MS)

    companion object {
        /** Runs the handshake. Closes [io] when it fails. */
        fun open(io: FrameIo, token: ByteArray): ClientSession {
            try {
                val hello = Handshake.helloPayload(Wire.PROTOCOL_MIN, Wire.PROTOCOL_MAX, Handshake.randomBytes(Wire.NONCE_BYTES))
                val ok = exchange(io, Frame(MsgType.HELLO, 0, hello), MsgType.HELLO_OK, Wire.HANDSHAKE_TIMEOUT_MS)
                val chosen = ok.payload[0].toInt() and 0xff
                if (chosen !in Wire.PROTOCOL_MIN..Wire.PROTOCOL_MAX) {
                    throw WireException(ErrorCode.UNSUPPORTED_VERSION, "server chose $chosen")
                }
                val nonceS = ok.payload.copyOfRange(1, 1 + Wire.NONCE_BYTES)
                val proof = ok.payload.copyOfRange(1 + Wire.NONCE_BYTES, ok.payload.size)
                if (!Handshake.same(proof, Handshake.serverProof(token, hello, chosen, nonceS))) {
                    throw WireException(ErrorCode.AUTH_FAILED, "the server does not know the token")
                }
                val mine = Handshake.appProof(token, hello, chosen, nonceS)
                exchange(io, Frame(MsgType.PROOF, 0, mine), MsgType.READY, Wire.HANDSHAKE_TIMEOUT_MS)
                return ClientSession(io, chosen)
            } catch (t: Throwable) {
                runCatching { io.close() }
                throw t
            }
        }

        private fun exchange(io: FrameIo, frame: Frame, answer: MsgType, timeoutMs: Long): Frame {
            io.write(frame)
            val reply = io.read(timeoutMs) ?: throw IOException("the server closed the connection")
            if (reply.type == MsgType.ERROR) throw RemoteError.of(reply)
            if (reply.type != answer || reply.id != frame.id) {
                throw WireException(ErrorCode.UNEXPECTED_MESSAGE, "got ${reply.type} for ${frame.type}")
            }
            return reply
        }
    }
}
