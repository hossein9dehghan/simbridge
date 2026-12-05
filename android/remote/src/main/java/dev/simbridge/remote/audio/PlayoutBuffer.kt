package dev.simbridge.remote.audio

import dev.simbridge.link.audio.AudioCodec

/**
 * The second phone's adaptive jitter buffer (`audio.md`), in 20 ms frames of any codec. The SIM phone's own one is another: what comes here comes in groups
 * of three frames. Pure: the time is passed in. One thread at a time.
 *
 * Playing starts, and starts again after it ran empty, once the buffer holds its target. The target follows how unevenly frames arrive. More than that is
 * never kept for long: after a stall the oldest frames go at once, and a buffer that stays too full for two seconds loses one frame at a time.
 *
 * The same sound may come on two ways: the first copy of an index is enough, and while both bring some, the buffer grows until the slower one also comes in
 * time. Then either can go without a hole.
 */
class PlayoutBuffer {
    /** One frame as it came on one way. */
    class Copy(val way: Int, val frame: ByteArray)

    class Stats {
        var played = 0
            internal set
        var gaps = 0
            internal set

        /** Pulls that found nothing while playing. */
        var underruns = 0
            internal set

        /** Came after their turn. */
        var late = 0
            internal set

        /** Thrown away to keep the delay short. */
        var skipped = 0
            internal set

        /** Frames made up to wait for the slower way. */
        var stretched = 0
            internal set

        /** Second copies. */
        var twice = 0
            internal set
    }

    /** One way: until when (in pulls) it counts as bringing something, and by how little its frames came before their turn. */
    private class Way(var until: Int = 0, var margin: Long = Long.MAX_VALUE)

    private val frames = HashMap<Long, ArrayList<Copy>>()
    private val ways = HashMap<Int, Way>()
    private var pulls = 0
    private var lastStretch = 0

    /** Which of the 64 indices before [next] were played; bit 0 is next - 1. */
    private var heard = 0L
    private var newest = 0L

    /** What plays next. */
    private var next = 0L
    private var isPlaying = false
    private var hasPlayed = false
    private var received = 0

    /** The smallest delay seen lately, and how much later than that frames came lately; in microseconds. */
    private var base: Long? = null
    private var spread = 0L

    /** Pulls in a row that found more than the target. */
    private var fullPulls = 0

    var target = START
        private set
    val stats = Stats()

    /** Both ways are bad: more delay is better than holes. */
    var isPatient = false

    /** Frames of media time from what plays next to the newest one. */
    val depth: Int get() = if (frames.isEmpty()) 0 else (newest - first + 1).toInt()
    private val first: Long get() = if (isPlaying) next else frames.keys.min()
    private val largest: Int get() = if (isPatient) PATIENT else MOST

    /** False: it came after its turn. [index]: larger than every one before on the same way. */
    fun insert(frame: ByteArray, index: Long, way: Int, nowMs: Long): Boolean {
        // From a way that is hopelessly behind: nothing is to be learnt, and it is not waited for.
        if (hasPlayed && next - index > largest && ways.keys.any { it != way }) {
            if (wasHeard(index)) stats.twice++ else stats.late++
            return false
        }
        adapt(index, nowMs)
        val mine = ways.getOrPut(way) { Way() }
        mine.until = pulls + BOTH
        if (isPlaying) mine.margin = minOf(mine.margin, index - next)
        if (hasPlayed && index < next) {
            // Of no harm when the other way had it.
            if (ways.size > 1 && wasHeard(index)) stats.twice++ else stats.late++
            return false
        }
        val there = frames[index]
        if (there != null) {
            if (there.none { it.way == way }) {
                stats.twice++
                there += Copy(way, frame)
            }
            return true
        }
        newest = if (frames.isEmpty()) index else maxOf(newest, index)
        frames[index] = arrayListOf(Copy(way, frame))
        // Never more than the largest target, also when nobody pulls.
        if (depth > largest) skip(newest - target + 1)
        return true
    }

    /** Every copy that has come of what plays now, the first one first. Empty: a gap, or nothing has arrived. */
    fun pull(): List<Copy> {
        pulls++
        if (!isPlaying) {
            if (frames.isEmpty() || depth < target) return emptyList()
            isPlaying = true
            hasPlayed = true
            advance(frames.keys.min())
            if (depth > target) skip(newest - target + 1)
        }
        if (frames.isEmpty()) {
            stats.underruns++
            isPlaying = false
            fullPulls = 0
            return emptyList()
        }
        if (stretches()) {
            stats.stretched++
            return emptyList()
        }
        if (depth > target && !isTwoWays) {
            if (++fullPulls >= CATCH_UP) {
                fullPulls = 0
                skip(next + 1)
            }
        } else {
            fullPulls = 0
        }
        val copies = frames.remove(next)
        advance(next + 1)
        if (copies == null) {
            stats.gaps++
            return emptyList()
        }
        heard = heard or 1
        stats.played++
        return copies
    }

    private fun skip(to: Long) {
        for (key in frames.keys.filter { it < to }) {
            frames.remove(key)
            stats.skipped++
        }
        if (isPlaying) advance(maxOf(next, to))
    }

    private fun advance(to: Long) {
        val by = to - next
        if (by <= 0) return
        next = to
        heard = if (by >= 64) 0 else heard shl by.toInt()
    }

    private fun wasHeard(index: Long): Boolean = (next - 1 - index).let { it in 0 until 64 && (heard ushr it.toInt()) and 1L == 1L }

    private val isTwoWays: Boolean get() = ways.size > 1 && ways.values.count { it.until >= pulls } > 1

    /** Waits one frame longer: what is heard is made up, and every frame after it has more time. */
    private fun stretches(): Boolean {
        if (!isTwoWays || pulls - lastStretch < STRETCH_GAP || depth >= largest - 1) return false
        if (ways.values.none { it.until >= pulls && it.margin < 0 }) return false
        lastStretch = pulls
        ways.values.forEach { it.margin = Long.MAX_VALUE }
        target = minOf(target + 1, largest)
        return true
    }

    private fun adapt(index: Long, nowMs: Long) {
        received++
        val delay = (nowMs - Pcm.FRAME_MS * index) * 1000
        val before = base
        if (before == null) {
            base = delay
            return
        }
        // The base rises slowly, so that a clock that runs differently, or a route that got longer, is forgotten.
        val risen = minOf(before + 200, delay)
        base = risen
        spread = maxOf(delay - risen, spread - 500)
        // One frame is being played, and one more must be there when a group of frames comes a little later than usual.
        val needed = ((spread + FRAME_US - 1) / FRAME_US).toInt() + 2
        val bounded = minOf(maxOf(needed, LEAST), largest)
        target = if (received < LEARNING) maxOf(bounded, START) else bounded
    }

    companion object {
        /** audio.md, in frames: 100 ms at the start, between 60 and 250 ms. */
        const val START = 5
        const val LEAST = 3
        const val MOST = 12

        /** With two ways that are both bad. */
        const val PATIENT = 20

        /** 2 s. */
        private const val CATCH_UP = 100

        /** Until then too little has arrived to judge. */
        private const val LEARNING = 50

        /** A way that brought nothing for 300 ms is not waited for, and at most every 100 ms one frame is made up for it. */
        private const val BOTH = 15
        private const val STRETCH_GAP = 5
        private const val FRAME_US = 20_000L
    }
}

/**
 * What the speaker gets: a jitter buffer, the decoders and the concealment. One thread at a time. Each way has its own decoder, because an Opus packet
 * builds on the one before it on the same way; a change of way is faded over, so that it makes no click.
 */
class Playout(codec: AudioCodec, way: Int) {
    private val buffer = PlayoutBuffer()
    private val decoders = hashMapOf(way to codec.decoder())

    /** What is heard now. */
    private var current = way

    /** Frames that were no frames of the codec: concealed like missing ones. */
    var undecodable = 0
        private set
    val stats: PlayoutBuffer.Stats get() = buffer.stats
    val target: Int get() = buffer.target
    var isPatient by buffer::isPatient

    /** A connection begins on this way: its first packet builds on nothing. */
    fun add(way: Int, codec: AudioCodec) {
        decoders[way] = codec.decoder()
    }

    /** False: it came after its turn. */
    fun insert(frame: ByteArray, index: Long, way: Int, nowMs: Long): Boolean = buffer.insert(frame, index, way, nowMs)

    /** The next 20 ms. */
    fun pull(): ByteArray {
        // Every copy is decoded: the other way may be the only one a moment later.
        val sounds = buffer.pull().mapNotNull { copy ->
            val sound = decoders[copy.way]?.decode(copy.frame)
            if (sound == null) undecodable++
            sound?.let { copy.way to it }
        }
        // No change without a need.
        sounds.firstOrNull { it.first == current }?.let { return it.second }
        val fresh = sounds.firstOrNull() ?: return decoders[current]?.conceal() ?: Pcm.silence
        val old = if (buffer.stats.played > 1) decoders[current]?.conceal() else null
        current = fresh.first
        return if (old == null) fresh.second else fade(old, fresh.second)
    }

    companion object {
        /** 10 ms. */
        private const val FADE = 160

        fun fade(from: ByteArray, to: ByteArray): ByteArray {
            val old = Pcm.samples(from)
            val mixed = Pcm.samples(to)
            for (i in 0 until minOf(FADE, old.size, mixed.size)) mixed[i] = (old[i] + (mixed[i] - old[i]) * (i + 1) / (FADE + 1)).toShort()
            return Pcm.bytes(mixed)
        }
    }
}
