package dev.simbridge.server

import java.io.IOException
import java.net.SocketTimeoutException

/** What the server does for an authenticated app. */
internal interface ServerActions {
    fun status(): Map<String, String>
    fun version(): Map<String, String>

    /** Grants WRITE_SECURE_SETTINGS to our own package and nothing else. Throws when refused. */
    fun grantSecureSettings()

    /** Allows MANAGE_ONGOING_CALLS to our own package and nothing else. Throws when refused. */
    fun grantCallControl()

    /** WRITE_SMS for our own package and nothing else, or back to Android's default. True: it is allowed now. Throws when refused. */
    fun allowMessages(on: Boolean): Boolean

    val audio: AudioEngine

    /** The display goes off, as with the sleep key. Throws when this phone is in an emergency call, or in one of another app. */
    fun screenOff()

    val silence: SilenceControl

    /** Of the last calls, as text: [dev.simbridge.link.audio.CallNumbers]. */
    fun soundNumbers(): String

    val share: ShareEngine

    /** The same over Bluetooth. */
    val bluetoothShare: ShareEngine

    val renew: RenewEngine

    val controls: ControlEngine

    /** Called after STOP_OK was sent. */
    fun stop()
}

/**
 * The server side of one connection: a state machine ([onFrame]) and the loop that feeds it
 * ([run]). The caller has already checked the peer's UID.
 */
internal class ServerSession(
    private val token: ByteArray,
    private val actions: ServerActions,
    private val nonce: () -> ByteArray = { Handshake.randomBytes(Wire.NONCE_BYTES) },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    enum class State { EXPECT_HELLO, EXPECT_PROOF, READY, CLOSED }
    enum class End { PEER_CLOSED, REFUSED, TIMEOUT, STOPPED, IO_ERROR }

    @Volatile var state = State.EXPECT_HELLO
        private set
    private var protocol = Wire.PROTOCOL_MIN
    private var expectedProof = ByteArray(0)
    private var stopping = false
    private var windowStart = 0L
    private var windowCount = 0
    private var audioCount = 0

    /** The answer to [frame]. After an ERROR that closes, [state] is CLOSED. */
    fun onFrame(frame: Frame): Frame = when (state) {
        State.EXPECT_HELLO -> hello(frame)
        State.EXPECT_PROOF -> proof(frame)
        State.READY -> request(frame)
        State.CLOSED -> throw IllegalStateException("closed")
    }

    private fun hello(frame: Frame): Frame {
        if (frame.type != MsgType.HELLO) return refuse(frame, ErrorCode.UNEXPECTED_MESSAGE, "expected HELLO")
        val chosen = Handshake.choose(frame.payload[0].toInt() and 0xff, frame.payload[1].toInt() and 0xff)
            ?: return refuse(frame, ErrorCode.UNSUPPORTED_VERSION, "server speaks ${Wire.PROTOCOL_MIN}..${Wire.PROTOCOL_MAX}")
        protocol = chosen
        val nonceS = nonce()
        expectedProof = Handshake.appProof(token, frame.payload, chosen, nonceS)
        state = State.EXPECT_PROOF
        val proof = Handshake.serverProof(token, frame.payload, chosen, nonceS)
        return Frame(MsgType.HELLO_OK, frame.id, byteArrayOf(chosen.toByte()) + nonceS + proof)
    }

    private fun proof(frame: Frame): Frame {
        if (frame.type != MsgType.PROOF) return refuse(frame, ErrorCode.UNEXPECTED_MESSAGE, "expected PROOF")
        if (!Handshake.same(frame.payload, expectedProof)) return refuse(frame, ErrorCode.AUTH_FAILED, "wrong proof")
        state = State.READY
        return Frame(MsgType.READY, frame.id)
    }

    private fun request(frame: Frame): Frame {
        val now = nowMs()
        if (now - windowStart >= 1_000) {
            windowStart = now
            windowCount = 0
            audioCount = 0
        }
        val tooMany = if (frame.type == MsgType.AUDIO_IO) ++audioCount > Wire.MAX_AUDIO_PER_SECOND else ++windowCount > Wire.MAX_REQUESTS_PER_SECOND
        if (tooMany) return refuse(frame, ErrorCode.TOO_MANY_REQUESTS, "slow down")
        return when (frame.type) {
            MsgType.PING -> Frame(MsgType.PONG, frame.id, frame.payload)
            MsgType.STATUS -> answer(frame) { Frame(MsgType.STATUS_OK, frame.id, Fields.encode(actions.status())) }
            MsgType.VERSION -> answer(frame) { Frame(MsgType.VERSION_OK, frame.id, Fields.encode(actions.version())) }
            MsgType.GRANT_SECURE_SETTINGS -> answer(frame) {
                actions.grantSecureSettings()
                Frame(MsgType.GRANT_OK, frame.id)
            }
            MsgType.GRANT_CALL_CONTROL -> answer(frame) {
                actions.grantCallControl()
                Frame(MsgType.GRANT_OK, frame.id)
            }
            MsgType.AUDIO_START -> {
                val source = AudioSource.of(frame.payload[0].toInt()) ?: return refuse(frame, ErrorCode.BAD_FRAME, "unknown audio source")
                if (protocol < 2 && frame.payload.size > 1) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
                val flags = if (frame.payload.size > 1) frame.payload[1].toInt() else 0
                answer(frame) {
                    Frame(MsgType.AUDIO_STARTED, frame.id, byteArrayOf(actions.audio.start(source, flags and 1 != 0, flags and 2 != 0).toByte()))
                }
            }
            MsgType.AUDIO_IO -> {
                val frames = AudioWire.split(frame.payload, 0) ?: return refuse(frame, ErrorCode.BAD_FRAME, "not whole audio frames")
                answer(frame) { Frame(MsgType.AUDIO_IO_OK, frame.id, actions.audio.io(frames).encode(protocol)) }
            }
            MsgType.AUDIO_STOP -> {
                actions.audio.stop()
                Frame(MsgType.AUDIO_STOPPED, frame.id)
            }
            MsgType.AUDIO_PREPARE -> {
                if (protocol < 4) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
                answer(frame) {
                    actions.audio.prepare()
                    Frame(MsgType.AUDIO_PREPARED, frame.id)
                }
            }
            MsgType.AUDIO_TAKE -> taking(frame) {
                actions.audio.take(((frame.payload[0].toInt() and 0xff) shl 8 or (frame.payload[1].toInt() and 0xff)).toLong())
                Frame(MsgType.AUDIO_TAKEN, frame.id)
            }
            MsgType.AUDIO_CALL -> taking(frame) {
                when (frame.payload[0].toInt()) {
                    0 -> actions.audio.drop()
                    1 -> actions.audio.call(active = false)
                    2 -> actions.audio.call(active = true)
                    else -> throw IOException("unknown change")
                }
                Frame(MsgType.AUDIO_CALL_OK, frame.id)
            }
            MsgType.SCREEN_OFF -> {
                if (protocol < 7) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
                answer(frame) {
                    actions.screenOff()
                    Frame(MsgType.SCREEN_OFF_OK, frame.id)
                }
            }
            MsgType.SILENCE_STATE -> silencing(frame) { Frame(MsgType.SILENCE_STATE_OK, frame.id, actions.silence.report().encode()) }
            MsgType.SILENCE_WISH -> silencing(frame) {
                val wish = SilenceWish.of(frame.payload[0].toInt()) ?: throw IOException("unknown wish")
                val step = SilenceReport.TestStep.entries.getOrNull(frame.payload[1].toInt())
                actions.silence.wish(wish, step, silent = frame.payload[2].toInt() == 1)
                Frame(MsgType.SILENCE_STATE_OK, frame.id, actions.silence.report().encode())
            }
            MsgType.SOUND_NUMBERS -> silencing(frame) { Frame(MsgType.SOUND_NUMBERS_OK, frame.id, actions.soundNumbers().toByteArray(Charsets.US_ASCII)) }
            MsgType.SHARE_STATE -> sharing(frame) { actions.share.report() }
            MsgType.SHARE_ON -> sharing(frame) { actions.share.on(ui = frame.payload[0].toInt() and 1 != 0) }
            MsgType.SHARE_OFF -> sharing(frame) { actions.share.off() }
            MsgType.RENEW_OPEN -> renewing(frame) {
                val ticket = actions.renew.open(String(frame.payload, Charsets.US_ASCII))
                Frame(MsgType.RENEW_OPENED, frame.id, Fields.encode(mapOf("name" to ticket.name, "password" to ticket.password)))
            }
            MsgType.RENEW_CLOSE -> renewing(frame) {
                actions.renew.close(paired = frame.payload[0].toInt() == 1)
                Frame(MsgType.RENEW_CLOSED, frame.id)
            }
            MsgType.CONTROL_STATE -> controlling(frame) { actions.controls.report() }
            MsgType.CONTROL_SET -> controlling(frame) {
                val (control, value) = ControlReport.decodeWish(frame.payload) ?: throw IOException("unknown control")
                actions.controls.set(control, value)
            }
            MsgType.CONTROL_SEEN -> controlling(frame) { actions.controls.seen() }
            MsgType.ALLOW_MESSAGES -> {
                if (protocol < 9) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
                val on = when (frame.payload[0].toInt()) {
                    0 -> false
                    1 -> true
                    else -> return refuse(frame, ErrorCode.BAD_FRAME, "unknown wish")
                }
                answer(frame) { Frame(MsgType.ALLOW_MESSAGES_OK, frame.id, byteArrayOf(if (actions.allowMessages(on)) 1 else 0)) }
            }
            MsgType.BLUETOOTH_SHARE -> {
                if (protocol < 9) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
                sharing(frame) {
                    when (BluetoothShare.entries.getOrNull(frame.payload[0].toInt())) {
                        BluetoothShare.STATE -> actions.bluetoothShare.report()
                        // What an iPhone asked for is taken back when no iPhone is there after it.
                        BluetoothShare.ON -> (frame.payload.getOrElse(1) { 0 }.toInt() and 1 != 0).let { here -> actions.bluetoothShare.on(ui = here, net = !here) }
                        BluetoothShare.OFF -> actions.bluetoothShare.off()
                        BluetoothShare.SEEN -> actions.bluetoothShare.seen()
                        null -> throw IOException("unknown action")
                    }
                }
            }
            MsgType.NETWORK_MODES -> {
                if (protocol < 9) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
                answer(frame) { Frame(MsgType.NETWORK_MODES_OK, frame.id, ControlReport.encodeModes(actions.controls.networkModes())) }
            }
            MsgType.STOP -> {
                stopping = true
                state = State.CLOSED
                Frame(MsgType.STOP_OK, frame.id)
            }
            else -> refuse(frame, ErrorCode.UNEXPECTED_MESSAGE, "${frame.type} is not a request")
        }
    }

    private fun sharing(frame: Frame, action: () -> ShareReport): Frame {
        if (protocol < 3) return refuse(frame, ErrorCode.BAD_FRAME, "not in this version")
        return answer(frame) { Frame(MsgType.SHARE_STATE_OK, frame.id, action().encode()) }
    }

    private fun taking(frame: Frame, action: () -> Frame): Frame =
        if (protocol < 6) refuse(frame, ErrorCode.BAD_FRAME, "not in this version") else answer(frame, action)

    private fun renewing(frame: Frame, action: () -> Frame): Frame =
        if (protocol < 5) refuse(frame, ErrorCode.BAD_FRAME, "not in this version") else answer(frame, action)

    private fun controlling(frame: Frame, action: () -> ControlReport): Frame =
        if (protocol < 8) refuse(frame, ErrorCode.BAD_FRAME, "not in this version") else answer(frame) { Frame(MsgType.CONTROL_STATE_OK, frame.id, action().encode()) }

    private fun silencing(frame: Frame, action: () -> Frame): Frame =
        if (protocol < 9) refuse(frame, ErrorCode.BAD_FRAME, "not in this version") else answer(frame, action)

    /** A failed action is reported; the session goes on. */
    private fun answer(frame: Frame, action: () -> Frame): Frame = try {
        action()
    } catch (e: Exception) {
        Frame.error(frame.id, ErrorCode.FAILED, e.message ?: e.javaClass.simpleName)
    }

    private fun refuse(frame: Frame, code: ErrorCode, message: String): Frame {
        state = State.CLOSED
        return Frame.error(frame.id, code, message)
    }

    /** Runs until the connection ends; always closes it. */
    fun run(io: FrameIo, onReady: () -> Unit = {}): End {
        val handshakeDeadline = nowMs() + Wire.HANDSHAKE_TIMEOUT_MS
        try {
            while (state != State.CLOSED) {
                val ready = state == State.READY
                val wait = if (ready) Wire.IDLE_TIMEOUT_MS else handshakeDeadline - nowMs()
                if (wait <= 0) return End.TIMEOUT
                val frame = try {
                    io.read(wait) ?: return End.PEER_CLOSED
                } catch (e: WireException) {
                    state = State.CLOSED
                    io.write(Frame.error(0, e.code, e.message ?: "bad frame"))
                    return End.REFUSED
                }
                io.write(onFrame(frame))
                if (!ready && state == State.READY) onReady()
            }
            return if (stopping) End.STOPPED else End.REFUSED
        } catch (e: SocketTimeoutException) {
            return End.TIMEOUT
        } catch (e: IOException) {
            return if (stopping) End.STOPPED else End.IO_ERROR
        } finally {
            state = State.CLOSED
            actions.audio.end()
            if (protocol >= 5) runCatching { actions.renew.stop() }
            runCatching { io.close() }
            if (stopping) actions.stop()
        }
    }
}
