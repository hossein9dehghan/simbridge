package dev.simbridge.remote.link

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.HandshakeException
import dev.simbridge.protocol.crypto.RecordException
import dev.simbridge.protocol.crypto.Records
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import dev.simbridge.protocol.link.Fragmenter
import dev.simbridge.protocol.link.LinkException
import dev.simbridge.protocol.link.LinkLimits
import dev.simbridge.protocol.link.MIN_FRAGMENT_LIMIT
import dev.simbridge.protocol.link.Preface
import dev.simbridge.protocol.link.Reassembler
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Ping
import dev.simbridge.protocol.v1.Pong
import dev.simbridge.protocol.v1.Error as ProtoError

/** Why a session ended. For state and tests only; the phone is never told. */
enum class EndReason {
    /** The handshake did not complete in time, or the phone never showed that it accepted it. */
    HANDSHAKE_TIMEOUT,

    /** TCP: nothing was received for too long. */
    IDLE_TIMEOUT,

    /** Not the paired phone, or the pairing secret does not match. */
    AUTHENTICATION,

    /** The peer broke crypto.md or transport.md. */
    PROTOCOL,

    /** The peer closed the connection, or it broke. */
    CLOSED,

    /** The phone said that it has ended the session, and the connection was still up. */
    RESET,

    /** Asked whether it is there, the phone did not answer in time. */
    UNRESPONSIVE,

    /** This side closed it. */
    LOCAL,
}

/** How messages travel on a connection. */
sealed interface LinkFraming {
    /** Fragments of at most [limit] bytes. */
    data class Gatt(val limit: Int) : LinkFraming
    data object Tcp : LinkFraming
    data object L2cap : LinkFraming

    val isStream: Boolean get() = this !is Gatt
}

/** Who to connect to, and how to show who we are. */
class Credentials(val staticKey: StaticKeyAgreement, responderStatic: ByteArray, pairingSecret: ByteArray? = null) {
    private val responder = responderStatic.copyOf()
    private val secret = pairingSecret?.copyOf()
    val responderStatic: ByteArray get() = responder.copyOf()

    /** Not null: pair mode. */
    val pairingSecret: ByteArray? get() = secret?.copyOf()
    override fun toString() = "Credentials(redacted)"
}

/** What a phone says in every Pong (`transport.md`). */
object PhoneFeatures {
    /** Sound on two ways at once (`audio.md`). */
    const val TWO_WAYS = 1

    /** Ping.use. */
    const val USE = 2
}

/**
 * The second phone's side of one connection: handshake, records, limits, timeouts, Ping and the matching of replies. No threads, no clock: what
 * arrives and the time are passed in, and the returned events are carried out in their order. After [Event.Closed] it is dead.
 *
 * @param connectedAtMs when the connection was made; the handshake's limit counts from here.
 */
class InitiatorSession(
    private val channel: Channel,
    private val framing: LinkFraming,
    private val credentials: Credentials,
    connectedAtMs: Long,
    private val limits: LinkLimits = LinkLimits(),
) {
    sealed interface Event {
        /** To the connection: one ATT value, or stream bytes. */
        class Write(val chunk: ByteArray) : Event

        /** The phone is authenticated, and records may flow. */
        data object Established : Event

        /** The first record of the phone: it accepted us, and in pair mode it has stored our key. */
        data object Confirmed : Event

        /** A control message that nobody waits for. */
        class Received(val envelope: Envelope) : Event

        /** The reply to the request with this id. */
        class Reply(val id: Long, val envelope: Envelope) : Event
        class RequestTimedOut(val id: Long) : Event

        /** The answer to a Ping. */
        class Answered(val id: Long) : Event
        class Audio(val frame: ByteArray) : Event
        class Closed(val reason: EndReason) : Event
    }

    private enum class State { IDLE, HELLO, FINISHED, OPEN, CLOSED }

    private val codec = MessageCodec(framing, limits)
    private val requests = RequestTracker()
    private val handshakeDeadline = connectedAtMs + limits.handshakeTimeoutMs
    private var initiator: Initiator? = null
    private var session: Session? = null
    private var state = State.IDLE
    private var confirmed = false
    private var establishedAt = 0L
    private var lastReceived = connectedAtMs
    private var lastSent = connectedAtMs
    private var lastPing: Long? = null

    /** Of the last Pong, see [PhoneFeatures]. */
    var features = 0
        private set

    init {
        if (channel == Channel.AUDIO) require(framing.isStream && credentials.pairingSecret == null) else require(framing != LinkFraming.L2cap)
    }

    val isOpen: Boolean get() = state == State.OPEN
    val isClosed: Boolean get() = state == State.CLOSED

    /** When [tick] must be called next, null if nothing is pending. */
    val nextDeadlineMs: Long?
        get() = when (state) {
            State.IDLE, State.HELLO, State.FINISHED -> handshakeDeadline
            State.CLOSED -> null
            State.OPEN -> when {
                channel != Channel.CONTROL -> null
                // GATT: the link layer notices a loss, and nothing may depend on a timer while the phones sleep.
                !watchesSilence -> listOfNotNull(confirmDeadline.takeUnless { confirmed }, requests.nextDeadline).minOrNull()
                else -> listOfNotNull(pingDue, lastReceived + limits.idleTimeoutMs, requests.nextDeadline).min()
            }
        }

    /** The stream preface and ClientHello. Once. */
    fun start(now: Long): List<Event> {
        if (state != State.IDLE) return if (isClosed) emptyList() else close(EndReason.PROTOCOL)
        if (now >= handshakeDeadline) return close(EndReason.HANDSHAKE_TIMEOUT)
        val secret = credentials.pairingSecret
        val fresh = try {
            Initiator(credentials.staticKey, credentials.responderStatic, if (secret == null) HandshakeMode.RESUME else HandshakeMode.PAIR, secret)
        } catch (_: IllegalArgumentException) {
            return close(EndReason.PROTOCOL)
        }
        val chunks = codec.encode(fresh.clientHello()).toMutableList()
        if (framing.isStream) chunks[0] = byteArrayOf(Preface.byte(channel)) + chunks[0]
        initiator = fresh
        state = State.HELLO
        return chunks.map { Event.Write(it) }
    }

    /** One received chunk: one notification, or any piece of the stream. */
    fun receive(chunk: ByteArray, now: Long): List<Event> {
        if (isClosed) return emptyList()
        if (state == State.IDLE) return close(EndReason.PROTOCOL)
        // On BLE what arrived is handled first: a deadline may have passed while nobody could run.
        if (framing.isStream) timeout(now)?.let { return close(it) }
        val events = ArrayList<Event>()
        try {
            codec.feed(chunk)
            while (!isClosed) process(codec.next() ?: break, now, events)
        } catch (_: ResetException) {
            events += close(EndReason.RESET)
        } catch (e: HandshakeException) {
            events += close(if (e.reason == HandshakeException.Reason.BAD_FINISHED_MAC) EndReason.AUTHENTICATION else EndReason.PROTOCOL)
        } catch (_: Exception) {
            events += close(EndReason.PROTOCOL)
        }
        return events
    }

    /** Whatever is due: timeouts, Ping, requests without an answer. */
    fun tick(now: Long): List<Event> {
        if (isClosed) return emptyList()
        timeout(now)?.let { return close(it) }
        if (channel != Channel.CONTROL || !isOpen) return emptyList()
        val events = ArrayList<Event>()
        requests.expire(now).mapTo(events) { Event.RequestTimedOut(it) }
        if (watchesSilence && pingDue <= now) events += sealPing(now, use = false).second
        return events
    }

    class TooLarge : Exception()

    class TooMany : Exception()

    /**
     * Seals a control message; the request id is given here, `in_reply_to` is kept. With [replyWithinMs] the id ends in [Event.Reply] or
     * [Event.RequestTimedOut].
     */
    fun send(envelope: Envelope.Builder, replyWithinMs: Long?, now: Long): Pair<Long, List<Event>> {
        check(channel == Channel.CONTROL && isOpen)
        if (replyWithinMs != null && requests.isFull) throw TooMany()
        val id = requests.allocate()
        val events = seal(envelope.setRequestId(id).build(), now)
        if (replyWithinMs != null) requests.expect(id, now + replyWithinMs) else if (envelope.inReplyTo == 0L) requests.sentWithoutWaiting(id)
        return id to events
    }

    /** Asks for a sign of life: [Event.Answered] with this id. [use]: this session is the active one from now on; only towards a phone that knows it. */
    fun ping(use: Boolean, now: Long): Pair<Long, List<Event>> {
        check(channel == Channel.CONTROL && isOpen)
        return sealPing(now, use)
    }

    fun sendAudio(frame: ByteArray): List<Event> {
        check(channel == Channel.AUDIO && isOpen)
        checkSize(frame.size)
        return codec.encode(session!!.sealer(Channel.AUDIO).seal(frame)).map { Event.Write(it) }
    }

    /** Nobody waits for it any more. */
    fun cancelRequest(id: Long) = requests.cancel(id)

    fun close(reason: EndReason): List<Event> {
        if (isClosed) return emptyList()
        state = State.CLOSED
        initiator = null
        session = null
        return listOf(Event.Closed(reason))
    }

    // ------------------------------------------------------------

    private val pingDue: Long
        get() {
            val quiet = minOf(lastSent, lastReceived) + limits.pingIntervalMs
            return lastPing?.let { maxOf(quiet, it + limits.pingIntervalMs) } ?: quiet
        }

    private val confirmDeadline get() = establishedAt + limits.handshakeTimeoutMs

    /** Pings and the limit of silence exist on TCP only. */
    private val watchesSilence get() = channel == Channel.CONTROL && framing == LinkFraming.Tcp

    private fun timeout(now: Long): EndReason? = when (state) {
        State.IDLE, State.HELLO, State.FINISHED -> EndReason.HANDSHAKE_TIMEOUT.takeIf { now >= handshakeDeadline }
        State.CLOSED -> null
        State.OPEN -> when {
            // The phone may have refused ClientFinished, or its answer got lost.
            !confirmed && !watchesSilence && channel == Channel.CONTROL -> EndReason.HANDSHAKE_TIMEOUT.takeIf { now >= confirmDeadline }
            watchesSilence -> EndReason.IDLE_TIMEOUT.takeIf { now >= lastReceived + limits.idleTimeoutMs }
            else -> null
        }
    }

    private fun process(message: ByteArray, now: Long, events: MutableList<Event>) {
        when (state) {
            State.IDLE, State.CLOSED -> error("not now")
            State.HELLO -> {
                initiator!!.readServerHello(message)
                state = State.FINISHED
            }
            State.FINISHED -> {
                val done = initiator!!.readServerFinished(message)
                val chunks = codec.encode(done.clientFinished)
                codec.handshakeCompleted()
                initiator = null
                session = done.session
                state = State.OPEN
                establishedAt = now
                lastSent = now
                lastReceived = now
                chunks.mapTo(events) { Event.Write(it) }
                events += Event.Established
                // Asks for a record right away: it shows that the phone accepted ClientFinished.
                if (channel == Channel.CONTROL) events += sealPing(now, use = false).second
            }
            State.OPEN -> record(message, now, events)
        }
    }

    private fun record(record: ByteArray, now: Long, events: MutableList<Event>) {
        val plain = try {
            session!!.opener(channel).open(record)
        } catch (e: RecordException) {
            throw e
        }
        if (channel == Channel.AUDIO) {
            accepted(now, events)
            events += Event.Audio(plain)
            return
        }
        val envelope = Envelope.parseFrom(plain)
        accepted(now, events)
        val known = envelope.payloadCase != Envelope.PayloadCase.PAYLOAD_NOT_SET
        if (envelope.requestId == 0L && envelope.inReplyTo == 0L) {
            // Never answer an Error with an Error.
            if (!envelope.hasError()) events += seal(refusal(0, ProtoError.Code.INVALID_ARGUMENT), now)
            return
        }
        when {
            envelope.hasPing() -> events += seal(
                Envelope.newBuilder().setRequestId(requests.allocate()).setInReplyTo(envelope.requestId)
                    .setPong(Pong.newBuilder().setPingSentAtMs(envelope.ping.sentAtMs)).build(),
                now,
            )
            envelope.hasPong() -> {
                features = envelope.pong.features
                events += Event.Answered(envelope.inReplyTo)
            }
            envelope.inReplyTo != 0L -> when (requests.reply(envelope.inReplyTo)) {
                RequestTracker.Reply.AWAITED -> events += Event.Reply(envelope.inReplyTo, envelope)
                RequestTracker.Reply.UNAWAITED -> if (known) events += Event.Received(envelope)
                null -> Unit // late, a duplicate, or nothing this side ever sent
            }
            known -> events += Event.Received(envelope)
            // A kind of message that this version does not know. Without an answer R would wait for one, and end the session over it.
            else -> events += seal(refusal(envelope.requestId, ProtoError.Code.UNSUPPORTED), now)
        }
    }

    private fun refusal(inReplyTo: Long, code: ProtoError.Code): Envelope =
        Envelope.newBuilder().setRequestId(requests.allocate()).setInReplyTo(inReplyTo).setError(ProtoError.newBuilder().setCode(code)).build()

    /** Only valid records count as a sign of life. */
    private fun accepted(now: Long, events: MutableList<Event>) {
        lastReceived = now
        if (confirmed) return
        confirmed = true
        events += Event.Confirmed
    }

    private fun sealPing(now: Long, use: Boolean): Pair<Long, List<Event>> {
        lastPing = now
        val id = requests.allocate()
        return id to seal(Envelope.newBuilder().setRequestId(id).setPing(Ping.newBuilder().setSentAtMs(maxOf(0, now)).setUse(use)).build(), now)
    }

    private fun seal(envelope: Envelope, now: Long): List<Event> {
        val plain = envelope.toByteArray()
        // Before sealing: a sealed record that is never sent would leave a gap in the counters.
        checkSize(plain.size)
        val chunks = codec.encode(session!!.sealer(Channel.CONTROL).seal(plain))
        lastSent = now
        return chunks.map { Event.Write(it) }
    }

    private fun checkSize(plain: Int) {
        if (plain + Records.OVERHEAD > codec.maxMessage) throw TooLarge()
    }
}

/** The single byte with which R says that a session is over. */
internal val RESET = byteArrayOf(0)

private class ResetException : Exception()

/** Messages to chunks and back, on fragments or on a stream. The first violation is final. */
internal class MessageCodec(private val framing: LinkFraming, private val limits: LinkLimits) {
    private val fragmenter = Fragmenter()
    private var complete = false
    private val reassembler = Reassembler { maxMessage }
    private val ready = ArrayDeque<ByteArray>()
    private var buffer = ByteArray(0)

    val maxMessage: Int
        get() = when {
            !complete -> limits.maxPreAuthMessage
            framing is LinkFraming.Gatt -> limits.maxGattMessage
            else -> limits.maxMessage
        }

    init {
        if (framing is LinkFraming.Gatt) require(framing.limit >= MIN_FRAGMENT_LIMIT)
    }

    fun handshakeCompleted() {
        complete = true
    }

    fun encode(message: ByteArray): List<ByteArray> = when (framing) {
        is LinkFraming.Gatt -> fragmenter.split(message, framing.limit)
        else -> listOf(Framing.encode(message))
    }

    fun feed(chunk: ByteArray) {
        if (framing is LinkFraming.Gatt) {
            if (chunk.contentEquals(RESET)) throw ResetException()
            reassembler.add(chunk)?.let(ready::addLast)
        } else {
            buffer += chunk
        }
    }

    /** Null: not whole yet. */
    fun next(): ByteArray? {
        if (framing is LinkFraming.Gatt) return ready.removeFirstOrNull()
        if (buffer.size < 4) return null
        var length = 0L
        for (i in 0 until 4) length = (length shl 8) or (buffer[i].toLong() and 0xff)
        if (length == 0L) throw LinkException(LinkException.Reason.EMPTY_MESSAGE)
        if (length > maxMessage) throw LinkException(LinkException.Reason.MESSAGE_TOO_LARGE)
        val end = 4 + length.toInt()
        if (buffer.size < end) return null
        val message = buffer.copyOfRange(4, end)
        buffer = buffer.copyOfRange(end, buffer.size)
        return message
    }
}

/** Request ids, and the replies that are still waited for. */
internal class RequestTracker {
    enum class Reply { AWAITED, UNAWAITED }

    private var next = 1L
    private val deadlines = HashMap<Long, Long>()

    /** Sent without waiting for a reply, the oldest first. */
    private val unawaited = LinkedHashSet<Long>()

    val nextDeadline: Long? get() = deadlines.values.minOrNull()
    val isFull: Boolean get() = deadlines.size >= CAPACITY

    fun allocate(): Long = next.also { next = if (next == Long.MAX_VALUE) 1 else next + 1 }

    fun expect(id: Long, deadlineMs: Long) {
        deadlines[id] = deadlineMs
    }

    fun sentWithoutWaiting(id: Long) {
        if (unawaited.size >= CAPACITY) unawaited.remove(unawaited.first())
        unawaited += id
    }

    /** Null for late and duplicate replies: every message has at most one. */
    fun reply(id: Long): Reply? = when {
        deadlines.remove(id) != null -> Reply.AWAITED
        unawaited.remove(id) -> Reply.UNAWAITED
        else -> null
    }

    fun cancel(id: Long) {
        deadlines.remove(id)
    }

    fun expire(now: Long): List<Long> = deadlines.filterValues { it <= now }.keys.sorted().onEach(deadlines::remove)

    private companion object {
        const val CAPACITY = 256
    }
}
