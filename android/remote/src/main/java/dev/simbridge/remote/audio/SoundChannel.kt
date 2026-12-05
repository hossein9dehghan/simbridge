package dev.simbridge.remote.audio

import dev.simbridge.link.audio.AudioCodec
import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.link.AudioConnection
import dev.simbridge.remote.link.AudioListener
import dev.simbridge.remote.link.Loop

/** The ways that the connection has for sound. [dev.simbridge.remote.link.LinkClient] is the real one. Everything on the loop. A way is the kind of its control session. */
interface SoundWays {
    /** With a session that the phone accepted. */
    val ways: Set<TransportKind>

    /** Where messages go. */
    val activeWay: TransportKind?

    /** The user allows both. */
    val mayMove: Boolean

    /** [dev.simbridge.remote.link.PhoneFeatures] */
    fun knows(feature: Int): Boolean

    /** How long a Ping took there; null: too long. */
    fun ping(kind: TransportKind, done: (Long?) -> Unit)

    /** Of Bluetooth, in dBm. */
    fun signal(done: (Int?) -> Unit)

    /** Whether the phone answers there now. If not, the session there and its sound are over. */
    fun ask(kind: TransportKind, withinMs: Long, done: (Boolean) -> Unit)

    /** Where messages go from now on; null: as the rule of transport.md says. */
    fun prefer(kind: TransportKind?)

    /** For the history. */
    fun soundMoved(kind: TransportKind)

    /** Bluetooth with short intervals. */
    fun hurry(on: Boolean)
    fun openAudio(kind: TransportKind, listener: AudioListener, done: (AudioConnection?) -> Unit)
}

/** Counts and times of a connection that carried sound. */
data class SoundNumbersOf(
    val way: TransportKind,
    val sent: Int,
    /** Frames given up because the network was too slow. */
    val dropped: Int,
    /** The longest time that the transport took to accept one frame. */
    val slowestSendMs: Long,
    val received: Int,
    val played: Int,
    val underruns: Int,
    val gaps: Int,
    val late: Int,
    val skipped: Int,
    val stretched: Int,
    val undecodable: Int,
    val bufferMs: Int,
)

/** The sound of one call. [SoundChannel] is the real one. */
interface CallSound {
    /** 20 ms of the microphone. While muted too: the time counts. Never waits; from any thread. */
    fun send(frame: ByteArray, isMuted: Boolean)

    /** The next 20 ms of the other side. Never waits; one thread at a time. */
    fun playout(): ByteArray

    /** Where it goes now. It may move by itself, without an end. */
    val way: TransportKind
    val isEnded: Boolean
    val numbers: SoundNumbersOf

    /** On the loop, once, whoever ended it. True: the phone stopped it, and it must not be opened again by itself. */
    var onEnded: (Boolean) -> Unit

    /** On the loop. Nothing is sent or played any more from now on. */
    fun stop()
}

/**
 * The sound of one call: 20 ms of PCM at a time in both directions, Opus on the way over Bluetooth and as it is over TCP (`audio.md`).
 *
 * It has one connection, or two that carry the same frames for a while ("Two ways"): then it goes on as long as one of them is open. It works from the moment
 * the phone agreed until the last connection ends; afterwards it does nothing and returns silence. No sound is logged or stored. On the loop, except where
 * [CallSound] says otherwise.
 */
class SoundChannel(private val loop: Loop, private val ways: SoundWays, val callId: String, private val codecs: (TransportKind) -> AudioCodec?) : CallSound {
    /** What happened on the connections, for whoever watches them. */
    internal sealed interface Event {
        class Arrived(val kind: TransportKind, val index: Long, val inTime: Boolean, val at: Long) : Event
        class Reported(val kind: TransportKind, val report: AudioReport, val index: Long?, val at: Long) : Event
        class Closed(val kind: TransportKind) : Event
    }

    /** How the sending goes on one way. */
    internal class Sending(val waitingMs: Long, val unacknowledgedMs: Long, val dropped: Int, val sent: Int)

    private val lock = Any()
    private val legs = LinkedHashMap<TransportKind, Leg>()
    private val index = OutgoingIndex()
    private var lastIndex: Long? = null
    private val recent = ArrayDeque<SendQueue.Frame>()
    private var playout: Playout? = null
    private var sent = 0
    private var dropped = 0
    private var slowestSend = 0L
    private var received = 0
    private var lastReceived = loop.nowMs()
    private var events = ArrayList<Event>()
    private var isStoppedByPhone = false
    private var isStoppedHere = false

    @Volatile
    override var isEnded = false
        private set
    override var onEnded: (Boolean) -> Unit = {}

    /** With two connections, the one that is trusted. */
    @Volatile
    override var way = TransportKind.TCP
        internal set

    /** One connection of it. */
    private inner class Leg(val kind: TransportKind, val codec: AudioCodec, joins: Boolean, var done: ((Boolean) -> Unit)?) : AudioListener {
        val exchange = AudioExchange(codec, callId, joins)
        val queue = SendQueue()
        private val packer by lazy { Packer(codec) }
        var connection: AudioConnection? = null

        /** Whether frames go out here, and whether the phone was asked to send here. */
        var flows = !joins
        var flowsOffAt: Long? = null

        /** The newest frame that was queued here. */
        var lastQueued = -1L

        /** Since when a frame is being handed over. */
        private var sendingSince: Long? = null
        private var sentHere = 0
        private var isStopping = false
        private var timer: Loop.Timer? = null

        fun open() = ways.openAudio(kind, this) { opened ->
            connection = opened
            when {
                opened == null -> ended(this)
                synchronized(lock) { isEnded || legs[kind] !== this } -> opened.close()
                !opened.send(exchange.start()) -> opened.close()
                else -> timer = loop.later(START_MS) { if (!exchange.isStarted) opened.close() }
            }
        }

        override fun onMessage(connection: AudioConnection, message: ByteArray) {
            if (!receive(this, message)) connection.close()
        }

        override fun onClosed(connection: AudioConnection) = ended(this)

        override fun onWritten(connection: AudioConnection) {
            if (connection.waitingBytes > 0) return
            if (isStopping) return connection.close()
            sendingSince?.let { since ->
                sendingSince = null
                synchronized(lock) {
                    slowestSend = maxOf(slowestSend, loop.nowMs() - since)
                    sent++
                    sentHere++
                }
            }
            pump()
        }

        /** Here, not on the sound thread: what the queue drops is never encoded. */
        fun pump() {
            val open = connection ?: return
            while (!isEnded && !isStopping && exchange.isStarted && open.isOpen && open.waitingBytes == 0) {
                val frame = synchronized(lock) { queue.poll() } ?: return
                val message = packer.pack(frame) ?: continue
                sendingSince = loop.nowMs()
                if (!open.send(message)) return
            }
        }

        fun settle(isOpen: Boolean) {
            timer?.cancel()
            val told = done
            done = null
            told?.invoke(isOpen)
        }

        /** With STOP. */
        fun stop() {
            val open = connection ?: return
            isStopping = true
            if (!open.isOpen || !open.send(AudioMessage.stop())) return open.close()
            loop.later(STOP_MS) { open.close() }
        }

        fun sending(now: Long) = Sending(sendingSince?.let { now - it } ?: 0, 0, queue.dropped, sentHere)
    }

    /** Sends START and waits for the phone's. [done]: it runs, or it never will. */
    fun start(kind: TransportKind, done: (Boolean) -> Unit) {
        val codec = codecs(kind) ?: return loop.post { done(false) }
        way = kind
        synchronized(lock) { playout = Playout(codec, number(kind)) }
        open(kind, codec, joins = false) { isOpen ->
            if (!isOpen) end()
            done(isOpen)
        }
    }

    /** Opens a second connection for the same sound; nothing flows there yet. The first one is not touched, whatever comes of it. */
    fun join(kind: TransportKind, done: (Boolean) -> Unit) {
        val codec = codecs(kind) ?: return loop.post { done(false) }
        open(kind, codec, joins = true, done)
    }

    private fun open(kind: TransportKind, codec: AudioCodec, joins: Boolean, done: (Boolean) -> Unit) {
        val leg = synchronized(lock) {
            if (isEnded || kind in legs) return@synchronized null
            if (joins) playout?.add(number(kind), codec)
            Leg(kind, codec, joins, done).also { legs[kind] = it }
        } ?: return loop.post { done(false) }
        leg.open()
    }

    // ------------------------------------------------------------ sound

    override fun send(frame: ByteArray, isMuted: Boolean) {
        if (frame.size != Pcm.BYTES) return
        val now = loop.nowMs()
        val wakes = synchronized(lock) {
            if (isEnded || legs.values.none { it.exchange.isStarted }) return
            val at = index.advance(now) ?: return
            lastIndex = at
            if (isMuted) {
                // What was said before waits no longer either.
                legs.values.forEach { it.queue.clear() }
                recent.clear()
                return
            }
            val fresh = SendQueue.Frame(at, frame)
            recent.addLast(fresh)
            if (recent.size > SendQueue.RECENT) recent.removeFirst()
            legs.values.filter { it.flows && it.exchange.isStarted }.onEach {
                it.queue.add(fresh)
                it.lastQueued = at
            }
        }
        if (wakes.isNotEmpty()) loop.post { wakes.forEach { it.pump() } }
    }

    override fun playout(): ByteArray = synchronized(lock) { if (isEnded) Pcm.silence else playout?.pull() ?: Pcm.silence }

    override val numbers: SoundNumbersOf
        get() = synchronized(lock) {
            val heard = playout?.stats ?: PlayoutBuffer.Stats()
            SoundNumbersOf(
                way, sent, dropped + legs.values.sumOf { it.queue.dropped }, slowestSend, received, heard.played, heard.underruns, heard.gaps, heard.late, heard.skipped, heard.stretched,
                playout?.undecodable ?: 0, (playout?.target ?: 0) * Pcm.FRAME_MS,
            )
        }

    /** How long nothing has come from the phone. Not a fault by itself: it may have nothing to say. */
    internal val silence: Long get() = loop.nowMs() - synchronized(lock) { lastReceived }

    /** The phone or this side ended it with STOP; otherwise it broke. */
    internal val wasStopped: Boolean get() = isStoppedByPhone || isStoppedHere

    override fun stop() {
        isStoppedHere = true
        val open = synchronized(lock) { legs.values.toList() }
        if (end()) open.forEach { it.stop() }
    }

    // ------------------------------------------------------------ two ways

    /** What of it is open. */
    internal val open: Set<TransportKind> get() = synchronized(lock) { legs.filterValues { it.exchange.isStarted }.keys.toSet() }
    internal val flowing: Set<TransportKind> get() = synchronized(lock) { legs.filterValues { it.flows }.keys.toSet() }

    internal fun setPatient(on: Boolean) = synchronized(lock) { playout?.isPatient = on }

    /** Both sides send on this connection from now on, or not any more. Only towards a phone that knows two ways. */
    internal fun setFlow(on: Boolean, kind: TransportKind) {
        val leg = synchronized(lock) {
            val leg = legs[kind]?.takeIf { it.exchange.isStarted } ?: return
            if (on) {
                beginFlow(leg)
            } else {
                leg.flows = false
                leg.flowsOffAt = loop.nowMs()
                leg.queue.clear()
            }
            leg
        }
        leg.connection?.send(AudioMessage.flow(on))
        leg.pump()
    }

    internal fun sending(kind: TransportKind): Sending = synchronized(lock) { legs[kind]?.sending(loop.nowMs()) ?: Sending(0, 0, 0, 0) }

    /** Since the last call, in order. */
    internal fun takeEvents(): List<Event> = synchronized(lock) { events.also { events = ArrayList() } }

    // ------------------------------------------------------------ internals

    /** Its number in the jitter buffer. */
    private fun number(kind: TransportKind) = if (kind == TransportKind.TCP) 0 else 1

    /** With what the other way may have lost a moment ago. Holds the lock. */
    private fun beginFlow(leg: Leg) {
        if (leg.flows) return
        leg.flows = true
        leg.flowsOffAt = null
        for (frame in recent) if (frame.index > leg.lastQueued) {
            leg.queue.add(frame, isRecent = true)
            leg.lastQueued = frame.index
        }
    }

    private fun note(event: Event) {
        events += event
        if (events.size > MOST_EVENTS) events.subList(0, MOST_EVENTS / 2).clear()
    }

    /** False when the connection must be closed. */
    private fun receive(leg: Leg, message: ByteArray): Boolean {
        val now = loop.nowMs()
        var started = false
        var wakes = false
        val goesOn = synchronized(lock) {
            if (isEnded || legs[leg.kind] !== leg) return false
            val event = leg.exchange.receive(message) ?: return false
            lastReceived = now
            when (event) {
                AudioExchange.Event.Started -> started = true
                is AudioExchange.Event.Media -> {
                    received++
                    val inTime = playout?.insert(event.frame, event.index, number(leg.kind), now) == true
                    note(Event.Arrived(leg.kind, event.index, inTime, now))
                    // Without having been asked to: the phone lost the other way. This side will notice later.
                    if (!leg.flows && leg.flowsOffAt?.let { now - it > TAIL_MS } != false) {
                        beginFlow(leg)
                        wakes = true
                    }
                }
                is AudioExchange.Event.Reported -> note(Event.Reported(leg.kind, event.report, lastIndex, now))
                AudioExchange.Event.Stopped -> {
                    isStoppedByPhone = true
                    return false
                }
            }
            true
        }
        if (started) leg.settle(true)
        if (wakes) leg.pump()
        return goesOn
    }

    /** One connection is over. */
    private fun ended(leg: Leg) {
        val isLast = synchronized(lock) {
            if (legs[leg.kind] !== leg) return
            // The phone's STOP is about the sound, not about one way.
            if (legs.size == 1 || isStoppedByPhone) return@synchronized true
            legs.remove(leg.kind)
            dropped += leg.queue.dropped
            note(Event.Closed(leg.kind))
            if (way == leg.kind) legs.values.firstOrNull { it.exchange.isStarted }?.let { way = it.kind }
            false
        }
        if (isLast) end()
        leg.settle(false)
    }

    private fun end(): Boolean {
        val open = synchronized(lock) {
            if (isEnded) return false
            isEnded = true
            legs.values.forEach { it.queue.clear() }
            recent.clear()
            legs.values.toList()
        }
        open.forEach {
            it.settle(false)
            // With STOP when this side ends it.
            if (!isStoppedHere) it.connection?.close()
        }
        loop.post { onEnded(isStoppedByPhone) }
        return true
    }

    private companion object {
        const val START_MS = 5_000L
        const val STOP_MS = 300L

        /** The phone's frames that were on their way when it was told to stop on a connection. */
        const val TAIL_MS = 1_000L
        const val MOST_EVENTS = 1000
    }
}
