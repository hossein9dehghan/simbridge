package dev.simbridge.remote.audio

import dev.simbridge.link.audio.AudioCodec
import dev.simbridge.link.audio.OpusCodec
import dev.simbridge.link.audio.OpusNative
import dev.simbridge.link.audio.PcmCodec
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.PhoneFeatures

/** Where the sound of a call goes now, for the call screen. */
data class SoundWay(
    val kind: TransportKind,
    val level: WayLevel,
    val reason: WayReason,
    /** The same sound goes on both ways at the moment. */
    val isDoubled: Boolean = false,
    /** Every way there is is bad. */
    val isWeak: Boolean = false,
)

/**
 * Opens the sound of a call and keeps it on the best way there is (`audio.md`, "Two ways"; [WayChooser] decides). On the loop.
 *
 * With a phone that knows two ways the sound moves by itself, and ends when both broke. Otherwise it stays on its transport; when it ended, it is opened
 * again: a dead transport is noticed in about 1.5 s of silence when another one is open, and opening again leads there.
 */
class SoundCarrier(
    private val loop: Loop,
    private val ways: SoundWays,
    private val isSaving: () -> Boolean = { false },
    private val codecs: (TransportKind) -> AudioCodec? = ::codec,
) {
    /** The sound that is open. */
    private inner class Carried(val channel: SoundChannel) {
        val chooser = WayChooser(channel.way, loop.nowMs())
        var reason = if (hasOther(channel.way)) WayReason.FIRST else WayReason.ONLY_WAY

        /** The phone knows two ways. Found out while the sound runs. */
        var knowsTwoWays = false
        var isOpening = false
        var nextPing = 0L
        var nextSignal = 0L
        var nextQuestion = 0L
        var lastSpoke: Long? = null
        var isHurried = false
        var known = ways.ways
        var shown = WayLevel.STRONG
        var level = WayLevel.STRONG
        var levelSince = loop.nowMs()
    }

    private val meters = WAYS.associateWith { WayMeter(it) }
    private val pinging = HashSet<TransportKind>()
    private var carried: Carried? = null
    private var last: SoundChannel? = null

    var sound: SoundWay? = null
        private set
    var onSound: (SoundWay?) -> Unit = {}

    private fun hasOther(kind: TransportKind) = (ways.ways - kind).isNotEmpty()
    private fun meter(kind: TransportKind) = meters.getValue(kind)

    // ------------------------------------------------------------ opening

    /** [done] is called once: when the phone agreed, or with null. Returns what gives it up; what opens then is stopped. */
    fun open(callId: String, done: (CallSound?) -> Unit): () -> Unit {
        var isGivenUp = false
        var trying: SoundChannel? = null
        fun finish(channel: SoundChannel?) {
            if (isGivenUp) return
            isGivenUp = true
            if (channel != null) carry(channel)
            done(channel)
        }

        fun attempt(limitMs: Long?, failed: (timedOut: Boolean) -> Unit) {
            val kind = ways.activeWay ?: return failed(false)
            val channel = SoundChannel(loop, ways, callId, codecs)
            trying = channel
            var over = false
            val timer = limitMs?.let {
                loop.later(it) {
                    if (over) return@later
                    over = true
                    channel.stop()
                    failed(true)
                }
            }
            channel.start(kind) { isOpen ->
                timer?.cancel()
                if (over) return@start
                over = true
                trying = null
                if (isOpen && isGivenUp) channel.stop() else if (isOpen) finish(channel) else failed(false)
            }
        }

        fun begin() {
            if (isGivenUp) return
            val kind = ways.activeWay ?: return finish(null)
            if (!hasOther(kind)) return attempt(null) { finish(null) }
            attempt(OPEN_MS) { timedOut ->
                // The phone's word counts; silence may be the transport's.
                if (!isGivenUp) ask(kind) { alive ->
                    // On the other transport, or with more patience.
                    if (alive && !timedOut) finish(null) else if (!isGivenUp) attempt(null) { finish(null) }
                }
            }
        }

        val before = last
        last = null
        val kind = ways.activeWay
        // Never before this returned.
        loop.post { if (before != null && before.isEnded && !before.wasStopped && kind == before.way && hasOther(kind)) ask(kind) { begin() } else begin() }
        return {
            isGivenUp = true
            trying?.stop()
        }
    }

    private fun ask(kind: TransportKind, done: (Boolean) -> Unit) = ways.ask(kind, ALIVE_MS) { alive ->
        if (!alive) meter(kind).broke(loop.nowMs())
        done(alive)
    }

    // ------------------------------------------------------------ carrying

    private fun carry(channel: SoundChannel) {
        last = channel
        meters.values.forEach { it.opened() }
        carried = Carried(channel)
        publish()
        look(channel)
    }

    private fun look(channel: SoundChannel) {
        loop.later(LOOK_MS) {
            val mine = carried?.takeIf { it.channel === channel } ?: return@later
            if (channel.isEnded) {
                carried = null
                if (mine.isHurried) ways.hurry(false)
                publish()
            } else {
                step(mine)
                look(channel)
            }
        }
    }

    private fun step(mine: Carried) {
        val channel = mine.channel
        val now = loop.nowMs()
        take(mine, channel.takeEvents())
        val lost = mine.known - ways.ways
        mine.known = ways.ways
        for (kind in lost) if (kind in channel.flowing) meter(kind).broke(now)
        if (!mine.knowsTwoWays && (ways.mayMove || channel.flowing.isNotEmpty()) && ways.knows(PhoneFeatures.TWO_WAYS)) {
            mine.knowsTwoWays = true
            // The first FLOW also asks for reports.
            channel.setFlow(true, channel.way)
        }
        if (!mine.isHurried && TransportKind.GATT in channel.open) {
            mine.isHurried = true
            ways.hurry(true)
        }
        // A transport that died without a word. With another one, its sessions end, and the sound goes on there.
        val kind = channel.way
        val silence = mine.lastSpoke?.let { now - it } ?: channel.silence
        val quiet = if (mine.knowsTwoWays) meter(kind).silence(now) ?: silence else channel.silence
        if (quiet >= SILENCE_MS && now >= mine.nextQuestion && hasOther(kind)) {
            mine.nextQuestion = now + QUESTION_MS
            ask(kind) {}
        }
        if (!mine.knowsTwoWays) return publish()
        measure(mine, now)
        val speaks = mine.lastSpoke?.let { now - it < QUIET_MS } == true
        val flowing = channel.flowing
        val open = channel.open
        val seen = WAYS.associateWith { way ->
            val sending = channel.sending(way)
            meter(way).sending(sending.waitingMs, sending.unacknowledgedMs, sending.dropped, sending.sent > 0, now)
            meter(way).flows(way in flowing, now)
            WayChooser.Way(meter(way).sample(speaks, now), way in open, ways.mayMove && way in ways.ways && !mine.isOpening)
        }
        mine.chooser.isSaving = isSaving()
        val decision = mine.chooser.decide(seen, now)
        decision.moved?.let { mine.reason = it }
        decision.opens?.let { join(mine, it) }
        val level = seen.getValue(decision.primary).sample.level
        if (level != mine.level) {
            mine.level = level
            mine.levelSince = now
        }
        if (now - mine.levelSince >= SETTLES_MS) mine.shown = mine.level
        if (decision.moved != null) {
            channel.way = decision.primary
            ways.soundMoved(decision.primary)
            // What is said about the call goes where its sound is.
            ways.prefer(if (decision.primary == TransportKind.GATT && TransportKind.TCP in ways.ways) TransportKind.GATT else null)
        }
        channel.setPatient(decision.isWeak)
        for (way in open) {
            val wanted = way in decision.flowing
            if (wanted == way in flowing) continue
            channel.setFlow(wanted, way)
            meter(way).flows(wanted, now)
        }
        publish()
    }

    private fun take(mine: Carried, events: List<SoundChannel.Event>) {
        for (event in events) when (event) {
            is SoundChannel.Event.Arrived -> {
                meter(event.kind).arrived(event.index, event.inTime, event.at)
                mine.lastSpoke = event.at
            }
            is SoundChannel.Event.Reported -> meter(event.kind).reported(event.report, event.index, event.at)
            is SoundChannel.Event.Closed -> meter(event.kind).opened()
        }
    }

    private fun measure(mine: Carried, now: Long) {
        if (now >= mine.nextPing) {
            mine.nextPing = now + PING_MS
            for (kind in ways.ways) if (pinging.add(kind)) ways.ping(kind) { ms ->
                pinging -= kind
                meter(kind).pinged(ms)
            }
        }
        if (now >= mine.nextSignal && TransportKind.GATT in ways.ways) {
            mine.nextSignal = now + SIGNAL_MS
            ways.signal { dBm -> dBm?.let(meter(TransportKind.GATT)::signal) }
        }
    }

    /** A second connection for the sound that runs. */
    private fun join(mine: Carried, kind: TransportKind) {
        mine.isOpening = true
        meter(kind).opened()
        mine.channel.join(kind) { isOpen ->
            if (carried !== mine) return@join
            mine.isOpening = false
            mine.chooser.opened(isOpen)
        }
    }

    private fun publish() {
        val new = carried?.let { SoundWay(it.channel.way, it.shown, it.reason, it.channel.flowing.size > 1, it.chooser.isBothWeak) }
        if (new == sound) return
        sound = new
        onSound(new)
    }

    companion object {
        private val WAYS = listOf(TransportKind.TCP, TransportKind.GATT)
        private const val LOOK_MS = 50L

        /** Between two Pings in a call, for the round trip. */
        private const val PING_MS = 2_000L
        private const val SIGNAL_MS = 1_000L

        /** The phone has said nothing anywhere for this long: silence is then no fault of a way. */
        private const val QUIET_MS = 3_000L

        /** The level on the screen changes when it was another for this long. */
        private const val SETTLES_MS = 1_000L

        /** Nothing heard for this long, and no answer to a Ping in [ALIVE_MS], ends the sessions there when another transport is open. */
        private const val SILENCE_MS = 500L
        private const val ALIVE_MS = 1_000L

        /** Between two questions while the phone has nothing to say (held, or its capture restarts). */
        private const val QUESTION_MS = 2_000L

        /** How long opening sound may take before its transport has to show that it works, while the other one waits. */
        private const val OPEN_MS = 1_500L

        /** audio.md: PCM over TCP, Opus over L2CAP. Null: this phone cannot. */
        fun codec(kind: TransportKind): AudioCodec? = if (kind == TransportKind.TCP) PcmCodec else OpusCodec.takeIf { OpusNative.available }
    }
}
