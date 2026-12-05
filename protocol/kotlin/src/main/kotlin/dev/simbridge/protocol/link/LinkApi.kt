package dev.simbridge.protocol.link

import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import java.util.concurrent.atomic.AtomicBoolean

/** How a connection reached us. Control runs on [GATT] (BLE) and [TCP] (IP); [L2CAP] carries audio only. */
enum class TransportKind { GATT, TCP, L2CAP }

/** The sending half of one connection, implemented by a transport. Methods must not block. */
interface LinkTransport {
    /** Queues one message; messages are transmitted in call order. False if it cannot be queued any more. */
    fun send(message: ByteArray): Boolean

    /** Like [send]; [onSent] runs when the whole message was handed over, on transports that can tell (GATT). */
    fun send(message: ByteArray, onSent: () -> Unit): Boolean = send(message)

    /** Drops the connection. Must be idempotent and may be called from any thread. */
    fun close()
}

/** The persistent list of paired initiators. Implementations must be thread-safe. */
interface PairedKeys {
    fun isPaired(initiatorStatic: ByteArray): Boolean

    /** Stores a key durably; throws if that is impossible. */
    fun add(initiatorStatic: ByteArray)

    fun remove(initiatorStatic: ByteArray)
}

/** Why a connection ended. For local logs and tests; never sent to the peer. */
enum class CloseReason {
    PEER_CLOSED,
    LOCAL_CLOSE,
    HANDSHAKE_FAILED,
    HANDSHAKE_TIMEOUT,
    IDLE_TIMEOUT,
    /** GATT: something that needs an Ack did not get one. */
    NO_ACK,
    /** A newer session of the same initiator and transport kind took its place. */
    REPLACED,
    /** A framing, fragmentation, record or Envelope rule was broken. */
    PROTOCOL_VIOLATION,
    AUDIO_WITHOUT_CONTROL,
    UNPAIRED,
    /** The peer does not read, or sends faster than we process. */
    OVERFLOW,
}

/**
 * An authenticated control connection. Unsolicited messages belong on the active session only (see
 * [LinkListener.onActiveChanged]); replies go on the session the request came from. All methods may be called from any
 * thread.
 */
interface ControlSession {
    /** `S_I`: identifies the paired iPhone. */
    val peerStaticKey: ByteArray
    val kind: TransportKind
    val isOpen: Boolean

    /** Sends an unsolicited envelope under a fresh request id; returns the id, or null if the session is closed. */
    fun send(envelope: Envelope.Builder): Long?

    /** Sends an envelope as is. False if the session is closed. */
    fun sendRaw(envelope: Envelope): Boolean

    fun close()
}

/** An authenticated audio connection. */
interface AudioSession {
    val peerStaticKey: ByteArray
    val kind: TransportKind
    val isOpen: Boolean

    /** Seals and sends one audio frame. False if the session is closed. */
    fun send(frame: ByteArray): Boolean

    fun close()
}

/** A request envelope from the iPhone. Exactly one reply is sent; later ones are dropped. */
class LinkRequest(val session: ControlSession, val envelope: Envelope) {
    private val replied = AtomicBoolean()

    fun reply(builder: Envelope.Builder): Boolean {
        if (!replied.compareAndSet(false, true)) return false
        if (session.send(builder.setInReplyTo(envelope.requestId)) != null) return true
        // The only way to fail on an open session is a reply above the message limit: say so instead of going silent.
        val tooLarge = ProtoError.newBuilder().setCode(ProtoError.Code.INTERNAL).setDetail("reply too large")
        session.send(Envelope.newBuilder().setInReplyTo(envelope.requestId).setError(tooLarge))
        return false
    }

    fun ack(): Boolean = reply(Envelope.newBuilder().setAck(dev.simbridge.protocol.v1.Ack.getDefaultInstance()))

    /** [detail] is developer-facing: never put message text, numbers or keys in it. */
    fun error(code: ProtoError.Code, detail: String = ""): Boolean =
        reply(Envelope.newBuilder().setError(ProtoError.newBuilder().setCode(code).setDetail(detail)))
}

/**
 * Receives everything that happens after authentication. Calls are serialized over all connections, in the
 * order the events happened, on the server's event executor; a slow implementation delays every other event (Pings
 * are answered independently), so hand real work to another thread.
 */
interface LinkListener {
    fun onPaired(peerStaticKey: ByteArray) {}
    fun onSessionOpened(session: ControlSession) {}
    fun onRequest(request: LinkRequest) {}

    /**
     * The session for unsolicited messages changed: IP when one is authenticated, otherwise BLE, otherwise none.
     * Comes after the [onSessionOpened] or [onSessionClosed] that caused it.
     */
    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {}

    /** An envelope with `in_reply_to`, or an Ack/Error. */
    fun onResponse(session: ControlSession, envelope: Envelope) {}
    fun onSessionClosed(session: ControlSession, reason: CloseReason) {}
    fun onAudioOpened(session: AudioSession) {}
    fun onAudioFrame(session: AudioSession, frame: ByteArray) {}
    fun onAudioClosed(session: AudioSession, reason: CloseReason) {}

    /**
     * The iPhone sent Unpair: its key is deleted and its sessions are closed. Not called for [LinkServer.unpair].
     */
    fun onUnpaired(peerStaticKey: ByteArray) {}

    /** Any connection ended, authenticated or not. For diagnostics. */
    fun onConnectionClosed(kind: TransportKind, reason: CloseReason) {}
}
