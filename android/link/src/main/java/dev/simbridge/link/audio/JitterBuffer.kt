package dev.simbridge.link.audio

/**
 * Evens out the arrival of frames. The player's own clock drives it: [pull] is called once per 20 ms of playing, and
 * that is the only time there is. The transports are reliable and ordered, so a gap was made by the sender and a
 * missing frame is merely late.
 *
 * The same sound may come on two ways (`audio.md`, "Two ways"): the first copy of an index is enough, and while both
 * bring some, the buffer grows until the slower one also comes in time. Then either can go without a hole.
 */
internal class JitterBuffer(
    /** audio.md: 60 ms at the start, between 40 and 250 ms; the iPhone sends an even stream. */
    startFrames: Int = 3,
    private val minFrames: Int = 2,
    private val maxFrames: Int = 12,
) {
    /** One frame as it came on [way]. */
    class Copy(val way: Any?, val bytes: ByteArray)

    sealed interface Out {
        /** Never empty. */
        class Frame(val copies: List<Copy>) : Out {
            val bytes: ByteArray get() = copies.first().bytes
        }

        /** Nothing here in time: the decoder makes something up. */
        data object Conceal : Out

        /** Silence: filling, or the other side sends nothing. */
        data object Nothing : Out
    }

    class Stats(
        val played: Long, val concealed: Long, val late: Long, val dropped: Long, val held: Int, val target: Int,
        /** Frames made up to wait for the slower way. */
        val stretched: Long = 0,
        /** Second copies. */
        val twice: Long = 0,
    )

    /** One way: until when (in pulls) it counts as bringing something, and by how little its frames came before their turn. */
    private class Way(var until: Long, var margin: Long = Long.MAX_VALUE)

    private val frames = java.util.TreeMap<Long, MutableList<Copy>>()
    private val ways = java.util.IdentityHashMap<Any, Way>()
    private var pulls = 0L
    private var lastStretch = 0L

    /** Which of the 64 indices before [next] were played; bit 0 is next - 1. */
    private var heard = 0L
    private var target = startFrames
    private var playing = false
    private var dry = false
    private var next = 0L
    private var misses = 0
    private var calm = 0
    private var window = 0
    private var lowest = Int.MAX_VALUE
    private var short = 0
    private var lowestShort = Int.MAX_VALUE
    private var played = 0L
    private var concealed = 0L
    private var late = 0L
    private var dropped = 0L
    private var stretched = 0L
    private var twice = 0L

    /** False: it came after its turn. [way]: null where there is only one. */
    @Synchronized
    fun put(index: Long, frame: ByteArray, way: Any? = null): Boolean {
        // From a way that is hopelessly behind: it is not waited for.
        if (way != null && next - index <= maxFrames) note(way, index)
        if (index < next) {
            // Of no harm when the other way had it.
            if (way != null && wasHeard(index)) {
                twice++
                return false
            }
            late++
            if (dry) grow() // it was only late: hold more. (After a pause of the sender the index has moved on.)
            dry = false
            return false
        }
        val there = frames[index]
        if (there != null) {
            if (there.none { it.way === way }) {
                twice++
                there += Copy(way, frame)
            }
            return true
        }
        frames[index] = mutableListOf(Copy(way, frame))
        // More than we would ever want to play: what came after a long stall.
        while (frames.size > maxFrames) {
            drop()
            advance(maxOf(next, frames.firstKey()))
        }
        return true
    }

    @Synchronized
    fun pull(): Out {
        pulls++
        if (!playing) {
            if (frames.size < target) return Out.Nothing
            playing = true
            misses = 0
            while (frames.size > target) drop() // a burst after a stall
            advance(frames.firstKey())
            restartWindow()
        }
        if (stretches()) {
            stretched++
            return Out.Conceal
        }
        var frame = frames.remove(next)
        if (frame == null && frames.isNotEmpty() && misses >= GAP) {
            advance(frames.firstKey()) // a longer gap: no use in waiting it out
            frame = frames.remove(next)
        }
        if (frame == null) return missing()
        misses = 0
        advance(next + 1)
        heard = heard or 1
        played++
        settle()
        return Out.Frame(frame)
    }

    private fun missing(): Out {
        advance(next + 1)
        misses++
        if (frames.isEmpty()) {
            dry = true
            if (misses > UNDERRUN) {
                playing = false
                return Out.Nothing
            }
        }
        concealed++
        return Out.Conceal
    }

    private fun advance(to: Long) {
        val by = to - next
        if (by <= 0) return
        next = to
        heard = if (by >= 64) 0 else heard shl by.toInt()
    }

    private fun wasHeard(index: Long): Boolean = (next - 1 - index).let { it in 0 until 64 && (heard ushr it.toInt()) and 1L != 0L }

    private fun note(way: Any, index: Long) {
        val known = ways.getOrPut(way) { Way(0) }
        known.until = pulls + BOTH
        if (playing) known.margin = minOf(known.margin, index - next)
    }

    private val isTwoWays: Boolean
        get() {
            if (ways.size < 2) return false
            ways.values.removeIf { it.until < pulls }
            return ways.size >= 2
        }

    /** Waits one frame longer: what is heard is made up, and every frame after it has more time. */
    private fun stretches(): Boolean {
        if (!isTwoWays || pulls - lastStretch < STRETCH_GAP || frames.size >= maxFrames - 1) return false
        if (ways.values.none { it.margin < 0 }) return false
        lastStretch = pulls
        ways.values.forEach { it.margin = Long.MAX_VALUE }
        grow()
        return true
    }

    private fun grow() {
        target = minOf(target + 1, maxFrames)
        calm = 0
        restartWindow()
    }

    private fun settle() {
        lowest = minOf(lowest, frames.size)
        lowestShort = minOf(lowestShort, frames.size)
        if (++short >= SHORT_WINDOW) {
            // So much more that it is not jitter: what a stall left behind.
            if (lowestShort >= target + MUCH && !isTwoWays) {
                repeat(lowestShort - target) { drop() } // none of them was needed in all this time
                if (frames.isNotEmpty()) advance(frames.firstKey())
                restartWindow()
            }
            short = 0
            lowestShort = Int.MAX_VALUE
        }
        if (++window >= WINDOW) {
            // Never below the target in all this time: this much delay is of no use.
            if (lowest > target && !isTwoWays) {
                drop()
                if (frames.isNotEmpty()) advance(frames.firstKey())
            }
            restartWindow()
        }
        if (++calm >= CALM) {
            calm = 0
            target = maxOf(target - 1, minFrames)
        }
    }

    private fun drop() {
        frames.pollFirstEntry()
        dropped++
    }

    private fun restartWindow() {
        window = 0
        lowest = Int.MAX_VALUE
        short = 0
        lowestShort = Int.MAX_VALUE
    }

    @Synchronized
    fun stats() = Stats(played, concealed, late, dropped, frames.size, target, stretched, twice)

    companion object {
        /** 2 s: `audio.md`. */
        const val WINDOW = 100

        /** 0.5 s, with 40 ms too much: `audio.md`. */
        const val SHORT_WINDOW = 25
        const val MUCH = 2

        /** 10 s without running dry. */
        const val CALM = 500

        /** Frames made up before a gap is skipped, and before playing stops. */
        const val GAP = 2
        const val UNDERRUN = 2

        /** A way that brought nothing for 300 ms is not waited for, and at most every 100 ms one frame is made up for it. */
        const val BOTH = 15
        const val STRETCH_GAP = 5
    }
}
