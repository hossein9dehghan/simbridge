package dev.simbridge.remote.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.link.LinkLimits
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Unpair
import dev.simbridge.protocol.v1.Error as ProtoError

/** Why something could not be done. Never carries content, numbers or keys. */
class LinkFailure(val kind: Kind, val code: ProtoError.Code? = null) : Exception("link: $kind${code?.let { " $it" }.orEmpty()}") {
    enum class Kind {
        /** No authenticated session now: nothing was sent. */
        NOT_CONNECTED,

        /** The session ended before the reply came. The phone may or may not have acted on it. */
        CONNECTION_LOST,

        /** No reply in time. The phone may or may not have acted on it. */
        TIMED_OUT,

        /** The phone answered with the Error [code]. */
        REMOTE,

        /** Larger than a record may be: nothing was sent. */
        TOO_LARGE,

        /** Too much unsent data, or too many requests that wait: nothing was sent. */
        BUSY,

        /** The phone offers no sound on that way, or refused it. */
        AUDIO_UNAVAILABLE,
    }

    /** Whether the phone may have acted on a request that failed like this. */
    val mayHaveHappened: Boolean get() = kind == Kind.CONNECTION_LOST || kind == Kind.TIMED_OUT

    fun isRemote(wanted: ProtoError.Code): Boolean = kind == Kind.REMOTE && code == wanted
}

/** One open connection, before any authentication. Everything is called on the loop, and calls back there. */
interface RemoteTransport {
    interface Events {
        /** One ATT value, or stream bytes. */
        fun onChunk(chunk: ByteArray)

        /** Once, for whatever reason but [close]. */
        fun onClosed()
    }

    val kind: TransportKind
    val framing: LinkFraming

    /** Which peripheral, or which advertisement. */
    val candidate: String

    /** When connecting succeeded (Bluetooth) or began (TCP). */
    val connectedAtMs: Long

    /** Once. Chunks that came before are given now. */
    fun start(events: Events)

    /** One at a time. [done]: the next one may be written, or it failed. */
    fun write(chunk: ByteArray, done: (Boolean) -> Unit)

    fun close()

    /** The phone at the other end is ours. */
    fun authenticated() {}

    /** Written, but not known to have arrived. 0 where nobody can tell. */
    val unacknowledgedBytes: Int get() = 0

    /** How strong the phone is heard, in dBm; null where nobody can tell. */
    fun signal(done: (Int?) -> Unit) = done(null)

    /** The matching stream for sound: L2CAP beside GATT, a second TCP connection beside TCP. */
    fun openAudio(done: (RemoteTransport?) -> Unit) = done(null)

    /** Bluetooth: short intervals while much is to be moved. */
    fun hurry(on: Boolean) {}
}

/** Drives one [InitiatorSession] over one [RemoteTransport]: what arrives, writing in order, timers, requests. On the loop. */
internal class SessionRunner(
    private val loop: Loop,
    channel: Channel,
    val transport: RemoteTransport,
    credentials: Credentials,
    limits: LinkLimits,
    private val listener: Listener,
) {
    interface Listener {
        fun onEstablished(runner: SessionRunner) {}
        fun onConfirmed(runner: SessionRunner) {}
        fun onReceived(runner: SessionRunner, envelope: Envelope) {}
        fun onAudio(runner: SessionRunner, frame: ByteArray) {}

        /** The transport took something, and is ready for more. */
        fun onWritten(runner: SessionRunner) {}

        /** Always the last one. */
        fun onClosed(runner: SessionRunner, reason: EndReason) {}
    }

    private val session = InitiatorSession(channel, transport.framing, credentials, transport.connectedAtMs, limits)
    private val outbox = ArrayDeque<ByteArray>()
    private var writing = false
    private val waiting = HashMap<Long, (Result<Envelope>) -> Unit>()
    private class Probe(val begin: Long, val done: (Long?) -> Unit, var timer: Loop.Timer? = null)

    private val probes = HashMap<Long, Probe>()
    private var lastChunk = Long.MIN_VALUE / 2
    private val deadline = Deadline(loop) { apply(session.tick(loop.nowMs())) }
    private var leaving: Loop.Timer? = null

    /** Queued, or being written. */
    @Volatile
    var unsentBytes = 0
        private set

    /** Why it is closed. */
    var closedFor: EndReason? = null
        private set

    val isOpen: Boolean get() = session.isOpen

    /** Somebody waits for an answer. */
    val isWaiting: Boolean get() = waiting.isNotEmpty()

    fun start() {
        transport.start(object : RemoteTransport.Events {
            override fun onChunk(chunk: ByteArray) {
                lastChunk = loop.nowMs()
                apply(session.receive(chunk, lastChunk))
            }

            override fun onClosed() {
                close(EndReason.CLOSED)
            }
        })
        if (!session.isClosed) apply(session.start(loop.nowMs()))
    }

    /** Why it is closed: this, or what came before. */
    fun close(reason: EndReason = EndReason.LOCAL): EndReason {
        apply(session.close(reason))
        return closedFor ?: reason
    }

    /** Tells the phone that it is forgotten here. The connection ends when the phone closes it, so that the message is not lost with it, or after a moment. */
    fun leave() {
        if (session.isClosed) return
        failWaiting()
        if (!session.isOpen || trySend(Envelope.newBuilder().setUnpair(Unpair.getDefaultInstance())) == null) {
            close()
            return
        }
        leaving = loop.later(LEAVE_MS) { close() }
    }

    /** Null: it could not be sent. */
    fun trySend(envelope: Envelope.Builder): Long? = try {
        send(envelope)
    } catch (_: LinkFailure) {
        null
    }

    fun send(envelope: Envelope.Builder): Long = queue(envelope, null)

    /** [done] is called once, with the reply (also an Error), or with a [LinkFailure]. Returns the request's id, or null if it failed at once. */
    fun request(envelope: Envelope.Builder, timeoutMs: Long, done: (Result<Envelope>) -> Unit): Long? {
        val id = try {
            queue(envelope, timeoutMs)
        } catch (e: LinkFailure) {
            done(Result.failure(e))
            return null
        }
        if (session.isClosed) done(Result.failure(LinkFailure(LinkFailure.Kind.CONNECTION_LOST))) else waiting[id] = done
        return id
    }

    fun cancelRequest(id: Long) {
        session.cancelRequest(id)
        waiting.remove(id)
    }

    /** Whether the phone said that it can do this ([PhoneFeatures]). */
    fun knows(feature: Int): Boolean = session.features and feature != 0

    /**
     * How long the answer to a Ping took; null without one. Something else that arrives only gives the answer more time, because a large message may be in
     * front of it: that the connection works does not mean that it is not late.
     */
    fun roundTrip(withinMs: Long, use: Boolean = false, done: (Long?) -> Unit) {
        if (!session.isOpen) return done(null)
        val (id, events) = try {
            session.ping(use, loop.nowMs())
        } catch (_: Exception) {
            return done(null)
        }
        val probe = Probe(loop.nowMs(), done)
        probes[id] = probe
        apply(events)
        if (id in probes) patience(id, probe, withinMs, PROBE_PATIENCE)
    }

    private fun patience(id: Long, probe: Probe, ms: Long, left: Int) {
        probe.timer = loop.later(ms) {
            if (probes[id] !== probe) return@later
            if (left > 0 && loop.nowMs() - lastChunk < PROBE_QUIET_MS) {
                patience(id, probe, PROBE_QUIET_MS, left - 1)
            } else {
                probes.remove(id)
                probe.done(null)
            }
        }
    }

    /** False: too much waits already, or it is over. */
    fun sendAudio(frame: ByteArray): Boolean {
        if (!session.isOpen || unsentBytes > SEND_LIMIT) return false
        return try {
            apply(session.sendAudio(frame))
            true
        } catch (_: InitiatorSession.TooLarge) {
            false
        }
    }

    // ------------------------------------------------------------

    private fun queue(envelope: Envelope.Builder, timeoutMs: Long?): Long {
        if (!session.isOpen) throw LinkFailure(LinkFailure.Kind.NOT_CONNECTED)
        if (unsentBytes > SEND_LIMIT) throw LinkFailure(LinkFailure.Kind.BUSY)
        val (id, events) = try {
            session.send(envelope, timeoutMs, loop.nowMs())
        } catch (_: InitiatorSession.TooLarge) {
            throw LinkFailure(LinkFailure.Kind.TOO_LARGE)
        } catch (_: InitiatorSession.TooMany) {
            throw LinkFailure(LinkFailure.Kind.BUSY)
        }
        apply(events)
        return id
    }

    private fun apply(events: List<InitiatorSession.Event>) {
        for (event in events) {
            when (event) {
                is InitiatorSession.Event.Write -> {
                    unsentBytes += event.chunk.size
                    outbox += event.chunk
                }
                InitiatorSession.Event.Established -> listener.onEstablished(this)
                InitiatorSession.Event.Confirmed -> listener.onConfirmed(this)
                is InitiatorSession.Event.Received -> listener.onReceived(this, event.envelope)
                is InitiatorSession.Event.Reply -> waiting.remove(event.id)?.invoke(Result.success(event.envelope))
                is InitiatorSession.Event.RequestTimedOut -> waiting.remove(event.id)?.invoke(Result.failure(LinkFailure(LinkFailure.Kind.TIMED_OUT)))
                is InitiatorSession.Event.Answered -> probes.remove(event.id)?.let {
                    it.timer?.cancel()
                    it.done(loop.nowMs() - it.begin)
                }
                is InitiatorSession.Event.Audio -> listener.onAudio(this, event.frame)
                is InitiatorSession.Event.Closed -> finish(event.reason)
            }
        }
        if (session.isClosed) return
        pump()
        if (unsentBytes > CLOSE_LIMIT) close(EndReason.CLOSED) // the phone stopped reading
        deadline.set(session.nextDeadlineMs)
    }

    private fun pump() {
        if (writing || session.isClosed) return
        val chunk = outbox.removeFirstOrNull() ?: return
        writing = true
        transport.write(chunk) { ok ->
            writing = false
            unsentBytes -= chunk.size
            if (ok) pump() else close(EndReason.CLOSED)
            if (ok && session.isOpen) listener.onWritten(this)
        }
    }

    private fun failWaiting() {
        val left = waiting.values.toList()
        waiting.clear()
        left.forEach { it(Result.failure(LinkFailure(LinkFailure.Kind.CONNECTION_LOST))) }
    }

    private fun finish(reason: EndReason) {
        if (closedFor != null) return
        closedFor = reason
        deadline.cancel()
        leaving?.cancel()
        transport.close()
        outbox.clear()
        val asked = probes.values.toList()
        probes.clear()
        failWaiting()
        asked.forEach {
            it.timer?.cancel()
            it.done(null)
        }
        listener.onClosed(this, reason)
    }

    private companion object {
        /** Above it new messages are refused. */
        const val SEND_LIMIT = 2 shl 20

        const val CLOSE_LIMIT = 4 shl 20

        /** How long the phone has to close after it was told that it is forgotten. */
        const val LEAVE_MS = 2_000L
        const val PROBE_QUIET_MS = 500L
        const val PROBE_PATIENCE = 20
    }
}
