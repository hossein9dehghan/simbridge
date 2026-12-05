package dev.simbridge.link.audio

import dev.simbridge.protocol.link.AudioSession
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.State
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The phone's side of audio connections (`audio.md`): joins one to the sound of the phone call, only while that call is
 * live. Nothing is stored or logged. Free of Android types.
 *
 * State lives on [executor] (one thread), which must also deliver the link's audio events.
 */
internal class AudioBridge(
    private val executor: ScheduledExecutorService,
    private val clock: LinkClock,
    /** The port, if call audio is ready now. */
    private val port: () -> CallAudioPort?,
    private val codecs: () -> List<AudioCodec> = { AudioCodec.all },
    private val tellSilence: (PhoneSilence) -> Unit = {},
    /** The call whose sound is joined to a connection now; null: none. */
    private val tellCarried: (String?) -> Unit = {},
    /** Debug builds only. */
    private val meters: () -> SoundMeter? = { null },
    private val observer: (Event) -> Unit = {},
) {
    enum class Event { STARTED, STOPPED }

    /** Every call that has not ended. */
    private val calls = HashMap<String, State>()
    /** Of them, those that the user went on with on this phone. */
    private val onPhone = HashSet<String>()
    private val connections = LinkedHashMap<AudioSession, Connection>()

    /** Which device ([dev.simbridge.link.store.peerTag]) has a call: only its START is taken (several.md). */
    private val owners = HashMap<String, String>()

    /** Calls in which the iPhone's voice must not be heard. */
    @Volatile
    private var muted = emptySet<String>()

    /** News of a call, in order, from any thread. */
    fun onCall(state: CallState) = post {
        if (state.state == State.ENDED) muted = muted - state.callId
        if (state.state == State.ENDED) calls.remove(state.callId) else calls[state.callId] = state.state
        if (state.onPhone && state.state != State.ENDED) onPhone += state.callId else onPhone -= state.callId
        connections.values.filter { it.callId == state.callId }.forEach { it.onCall() }
    }

    /** [peer] has the call from now on, or nobody. The sound of another device ends. From any thread. */
    fun onOwner(callId: String, peer: String?) = post {
        if (peer == null) owners.remove(callId) else owners[callId] = peer
        if (peer != null) connections.values.filter { it.callId == callId && it.peer != peer }.forEach { it.lose() }
    }

    /** Whatever the iPhone still sends is dropped. From any thread. */
    fun setMuted(callId: String, on: Boolean) = post { muted = if (on && callId in calls) muted + callId else muted - callId }

    fun onAudioOpened(session: AudioSession) {
        val connection = Connection(session)
        connections[session] = connection
        post(START_MS) { connection.startTimeout() }
    }

    fun onAudioFrame(session: AudioSession, message: ByteArray) {
        connections[session]?.onMessage(message)
    }

    fun onAudioClosed(session: AudioSession, @Suppress("UNUSED_PARAMETER") reason: CloseReason) {
        connections.remove(session)?.gone()
    }

    /** Of the sound that is open, for tests and the harness. */
    fun stats(): JitterBuffer.Stats? = opened()?.jitter?.stats()

    /** Frames from the iPhone that the codec could not read, and frames to it that were dropped. */
    fun lost(): Pair<Long, Long> = opened()?.run { undecodable to legs.sumOf { it.sender?.dropped ?: 0 } } ?: (0L to 0L)

    /** On which ways the sound can go now, and on which of them we send. */
    fun ways(): List<Pair<TransportKind, Boolean>> = opened()?.legs?.map { it.session.kind to it.flows } ?: emptyList()

    private fun opened() = connections.values.firstOrNull { it.phase == Phase.OPEN }?.sound

    private enum class Phase { NEW, WAITING, OPEN, CLOSED }

    /** One audio connection. Several of them may carry one [Sound]. */
    private inner class Connection(val session: AudioSession) {
        val peer = dev.simbridge.link.store.peerTag(session.peerStaticKey)
        var phase = Phase.NEW
        var callId: String? = null
        var sound: Sound? = null
            private set
        lateinit var codec: AudioCodec
            private set
        private lateinit var start: ByteArray

        @Volatile
        var sender: AudioSender? = null
            private set
        private var backlog: Backlog? = null

        /** Whether what the phone hears goes here. Changed with the sound's lock. */
        @Volatile
        var flows = false

        /** The newest frame that was offered here. Used with the sound's lock. */
        var lastOffered = -1L
        private var lastIn = -1L
        private var received = 0L
        private var late = 0L

        /** The iPhone sent FLOW here, so it understands REPORT. */
        private var reports = false

        /** Null also for a call that is not the iPhone's any more. */
        private val callState get() = if (callId in onPhone) null else calls[callId]

        fun startTimeout() {
            if (phase == Phase.NEW || phase == Phase.WAITING) close()
        }

        fun onMessage(bytes: ByteArray) {
            if (phase == Phase.CLOSED) return
            when (val message = AudioMessage.parse(bytes)) {
                null -> close()
                is AudioMessage.Start -> start(message, bytes)
                is AudioMessage.Join -> join(message, bytes)
                is AudioMessage.Flow -> flow(message.on)
                is AudioMessage.Media -> media(message)
                AudioMessage.Stop -> close()
            }
        }

        private fun offered(id: Int) = codecs().firstOrNull { it.id == id && session.kind in it.transports }

        private fun start(message: AudioMessage.Start, bytes: ByteArray) {
            val codec = offered(message.codec)
            if (phase != Phase.NEW || codec == null || port() == null) return close()
            // Another device has this call.
            if (owners[message.callId].let { it != null && it != peer }) return close()
            this.codec = codec
            callId = message.callId
            start = bytes.copyOf()
            phase = Phase.WAITING
            // Ringing: it was just answered, and Android has not told us yet.
            if (callState != State.RINGING) onCall()
        }

        /** Another way for the sound that this iPhone has. The first one is not touched, whatever happens here. */
        private fun join(message: AudioMessage.Join, bytes: ByteArray) {
            val codec = offered(message.codec)
            val with = connections.values.firstOrNull {
                it !== this && it.phase == Phase.OPEN && it.callId == message.callId && it.session.peerStaticKey.contentEquals(session.peerStaticKey)
            }?.sound
            if (phase != Phase.NEW || codec == null || with == null) return close()
            this.codec = codec
            callId = message.callId
            start = bytes.copyOf()
            open(with, flows = false)
        }

        private fun flow(on: Boolean) {
            if (phase != Phase.OPEN) return close()
            if (!reports) {
                reports = true
                post(REPORT_MS) { report() }
            }
            sound?.setFlow(this, on)
        }

        private fun report() {
            if (phase != Phase.OPEN) return
            if (flows) session.send(AudioMessage.report(if (lastIn < 0) AudioMessage.MAX_INDEX else lastIn, received, late))
            post(REPORT_MS) { report() }
        }

        private fun media(message: AudioMessage.Media) {
            if (phase != Phase.OPEN || message.index <= lastIn || message.frame.size !in codec.frameBytes) return close()
            lastIn = message.index
            received++
            if (sound?.jitter?.put(message.index, message.frame, this) == false) late++
        }

        fun onCall() {
            val state = callState
            when (phase) {
                Phase.WAITING -> when (state) {
                    State.RINGING -> Unit
                    State.ACTIVE, State.DIALING -> open()
                    else -> close()
                }
                Phase.OPEN -> if (state == null) finish() else sound?.onCall()
                else -> Unit
            }
        }

        private fun open() {
            // The phone has one sound; the newest START has it.
            connections.values.filter { it !== this && it.phase == Phase.OPEN }.forEach { it.finish() }
            open(Sound(checkNotNull(callId)), flows = true)
        }

        private fun open(sound: Sound, flows: Boolean) {
            val encoder = codec.encoder()
            val (sent, found) = Backlog.find { session.send(start) }
            if (!sent) return close()
            backlog = found
            phase = Phase.OPEN
            val meter = meters()
            sender = AudioSender(session, found, encoder, meter = meter)
            this.sound = sound
            sound.add(this, flows)
            meter?.let { post(SoundMeter.EVERY_MS) { measure(it) } }
        }

        private fun measure(meter: SoundMeter) {
            val sound = sound
            if (phase != Phase.OPEN || sound == null) return
            val j = sound.jitter.stats()
            meter.show("via", session.kind)
            meter.show("flows", if (flows) 1 else 0)
            meter.max("write_ms", backlog?.slowestWriteMs() ?: 0)
            meter.total("played", j.played)
            meter.total("concealed", j.concealed)
            meter.total("in_late", late)
            meter.total("in_dropped", j.dropped)
            meter.total("in_twice", j.twice)
            meter.total("stretched", j.stretched)
            meter.total("undecodable", sound.undecodable)
            meter.show("held_ms", j.held * CallAudioPort.FRAME_MS)
            meter.show("target_ms", j.target * CallAudioPort.FRAME_MS)
            meter.tick()
            post(SoundMeter.EVERY_MS) { measure(meter) }
        }

        private fun end(): Boolean {
            if (phase == Phase.CLOSED) return false
            phase = Phase.CLOSED
            sound?.remove(this)
            return true
        }

        /** A rule was broken, or there is nothing to say. */
        private fun close() {
            if (!end()) return
            session.close()
            sender?.stop()
        }

        private fun finish() {
            if (end()) sender?.stop()
        }

        fun gone() {
            end()
            sender?.stop()
        }

        /** Another device has the call now. */
        fun lose() = finish()
    }

    /** The sound of one call for one iPhone, over one or more connections that count the same frames. */
    private inner class Sound(val callId: String) {
        val jitter = JitterBuffer()
        val legs = CopyOnWriteArrayList<Connection>()

        @Volatile
        var undecodable = 0L
            private set
        private var run: Run? = null
        private val openedMs = clock.nowMs()

        /** Guards what goes out: which frame is the last, who gets it. */
        private val out = Any()
        private var lastOut = -1L
        private val recent = ArrayDeque<Pair<Long, ByteArray>>()

        private val callState get() = if (callId in onPhone) null else calls[callId]
        private val wanted get() = legs.isNotEmpty() && (callState == State.ACTIVE || callState == State.DIALING)

        fun add(leg: Connection, flows: Boolean) {
            val isFirst = legs.isEmpty()
            legs += leg
            if (flows) setFlow(leg, true)
            if (!isFirst) return
            observer(Event.STARTED)
            connectPort()
        }

        fun remove(leg: Connection) {
            if (!legs.remove(leg)) return
            if (legs.isEmpty()) {
                disconnectPort()
                observer(Event.STOPPED)
            } else if (legs.none { it.flows }) {
                // The way broke on which the sound went. The iPhone may not know it yet.
                legs.forEach { setFlow(it, true) }
            }
        }

        fun setFlow(leg: Connection, on: Boolean): Unit = synchronized(out) {
            if (on && !leg.flows) {
                // What the other way may have lost a moment ago.
                for ((index, frame) in recent) if (index > leg.lastOffered) offer(leg, index, frame, more = RECENT - KEPT)
            }
            leg.flows = on
        }

        private fun offer(leg: Connection, index: Long, frame: ByteArray, more: Int = 0) {
            leg.lastOffered = index
            leg.sender?.offer(index, frame, more)
        }

        fun onCall() {
            if (wanted) connectPort() else disconnectPort() // on hold: the phone's sound is another call's
        }

        private fun connectPort() {
            if (!wanted || run != null) return
            val fresh = Run()
            run = fresh
            val stream = try {
                port()?.open(fresh)
            } catch (_: RuntimeException) {
                null
            }
            if (stream != null) {
                fresh.stream = stream
                tellCarried(callId)
            } else {
                fresh.onClosed()
            }
        }

        private fun disconnectPort() {
            val old = run ?: return
            run = null
            old.close()
        }

        /** One use of the port. */
        private inner class Run : CallAudioPort.Callbacks {
            var stream: AutoCloseable? = null

            @Volatile
            private var closed = false
            private var offset: Long? = null
            private val player = WayPlayer { undecodable++ }

            fun close() {
                closed = true
                tellSilence(PhoneSilence.NONE)
                tellCarried(null)
                try {
                    stream?.close()
                } catch (_: Exception) {
                }
            }

            override fun onDownlink(index: Long, frame: ByteArray) {
                if (closed || frame.size != CallAudioPort.FRAME_BYTES) return
                synchronized(out) {
                    // Media time goes on while there is no port.
                    val base = offset ?: (maxOf(lastOut + 1, (clock.nowMs() - openedMs) / CallAudioPort.FRAME_MS) - index).also { offset = it }
                    val at = base + index
                    if (at <= lastOut || at > AudioMessage.MAX_INDEX) return
                    lastOut = at
                    recent.addLast(at to frame)
                    if (recent.size > RECENT) recent.removeFirst()
                    for (leg in legs) if (leg.flows) offer(leg, at, frame)
                }
            }

            override fun nextUplink(): ByteArray? {
                if (closed) return null
                // Also when nobody may hear it: the decoders must stay in step.
                val frame = player.play(jitter.pull()) { (it as Connection).codec.decoder() }
                return if (muted.isNotEmpty() && callId in muted) null else frame
            }

            override fun onSilence(state: PhoneSilence) = post { if (run === this) tellSilence(state) }

            override fun onClosed() = post {
                closed = true
                if (run !== this) return@post
                run = null
                tellSilence(PhoneSilence.NONE)
                tellCarried(null)
                // For example the shell server restarts, or the call is not in the phone's audio yet.
                if (wanted) post(RETRY_MS) { connectPort() }
            }
        }
    }

    private fun post(delayMs: Long = 0, action: () -> Unit) {
        try {
            executor.schedule(
                {
                    try {
                        action()
                    } catch (_: Exception) {
                        // Nothing about audio or calls may be logged.
                    }
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: RejectedExecutionException) {
            // shutting down
        }
    }

    companion object {
        /** START must come, and a ringing call must be answered, within this time (local policy). */
        const val START_MS = 10_000L
        const val RETRY_MS = 500L

        /** audio.md: how often an iPhone that asked is told how its sound comes, and how many frames a way that begins gets first. */
        const val REPORT_MS = 500L
        const val RECENT = 8
        private const val KEPT = 5
    }
}
