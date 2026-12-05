package dev.simbridge.remote.audio

import dev.simbridge.protocol.link.TransportKind

/** Why the sound is where it is. */
enum class WayReason {
    /** There is no other way. */
    ONLY_WAY,

    /** It was there first and is good enough. */
    FIRST,

    /** The other way became weak: this was seen coming, or sound began to fail there. */
    OTHER_WEAK,

    /** Nothing came on the other way any more. */
    OTHER_STALLED,

    /** The connection of the other way broke. */
    OTHER_LOST,

    /** This way is good (again). */
    BETTER,

    /** Both are bad: sound goes on both, and this one is the less bad. */
    BOTH_WEAK,
}

/**
 * Decides on which way the sound of a call goes, and when both are used at once. Pure: what is seen and the time are passed in, and the caller does what is
 * decided. A way is the kind of its control session: TCP or GATT.
 *
 * A change is never a jump: the second way carries the same sound for a moment, and only when it has shown that it can do it alone does the first one stop.
 * That costs little, so it begins early (a stall, a fall of quality), while the change itself needs reasons that last, and a minimum time between two.
 */
class WayChooser(primary: TransportKind, now: Long, val rules: Rules = Rules()) {
    /** One way as it is now. [isOpen]: a sound connection is open there. [isPossible]: there is a control session, so one could be opened. */
    class Way(val sample: WaySample, val isOpen: Boolean, val isPossible: Boolean)

    data class Decision(
        /** Where the sound is. */
        val primary: TransportKind,
        /** Where it is sent. */
        val flowing: Set<TransportKind>,
        /** A sound connection that should be opened now, and wait. */
        val opens: TransportKind? = null,
        /** Set when [primary] is another than before. */
        val moved: WayReason? = null,
        /** Every way there is is bad. */
        val isWeak: Boolean = false,
    )

    /** Times in ms. */
    class Rules(
        /** Nothing for this long (the SIM phone sends every 60 ms): the other way helps at once. */
        val stall: Long = 160,
        /** So much sound on its way without an acknowledgement. */
        val pileUp: Long = 180,
        /** Below this the other way helps: that is cheap. */
        val helped: Double = 75.0,
        /** Below this, or expected to be below the second, the sound goes to the other way. */
        val weak: Double = 45.0,
        val expectedWeak: Double = 35.0,
        /** From this on it is good (again). */
        val good: Double = 60.0,
        val recoveredScore: Double = 85.0,
        val strong: Double = 75.0,
        /** Both ways at least for this long before one stops. */
        val overlap: Long = 400,
        /** How much better the other one must be. */
        val margin: Double = 10.0,
        /** Help ends when the first way was good for this long. */
        val recovered: Long = 2_000,
        /** Help that led to nothing for this long ends in a choice between the two. */
        val longHelp: Long = 10_000,
        /** Between two changes that nothing forces. */
        val rest: Long = 10_000,
        /** Between two that a weak way forces. */
        val shortRest: Long = 3_000,
        /** How long the preferred way must be strong before the sound returns to it; doubled each time that was a mistake. */
        val proof: Long = 10_000,
        val longestProof: Long = 80_000,
        /** A return to the preferred way that had to be taken back within this time was a mistake. */
        val mistake: Long = 60_000,
        /** A second connection is opened this long after the sound began. */
        val standbyAfter: Long = 2_000,
        /** Between two attempts to open it. */
        val standbyRetry: Long = 5_000,
        /** Both bad for this long. */
        val bothWeak: Long = 1_000,
    )

    private enum class Goal { HELP, IMPROVE }
    private class Both(val since: Long, var goal: Goal, var goodSince: Long? = null, var badSince: Long? = null)

    /** Battery saver: no second connection until the first one needs it, and no return to the preferred way. */
    var isSaving = false

    /** Wi-Fi: less delay, more room, and Bluetooth stays free for control. */
    private val preferred = TransportKind.TCP

    var primary = primary
        private set
    private val began = now
    private var both: Both? = null
    private var movedAt: Long? = null
    private var returnedAt: Long? = null
    private var proof = rules.proof
    private var strongSince: Long? = null
    private var helpEndedAt: Long? = null
    private var lastOpening: Long? = null
    private var weakSince: Long? = null
    private var openingPause = rules.standbyRetry

    /** Every way there is is bad. */
    var isBothWeak = false
        private set

    /** How the opening of the second connection ended. */
    fun opened(isOpen: Boolean) {
        openingPause = if (isOpen) rules.standbyRetry else minOf(openingPause * 2, 60_000)
    }

    fun decide(ways: Map<TransportKind, Way>, now: Long): Decision {
        val other = if (primary == TransportKind.TCP) TransportKind.GATT else TransportKind.TCP
        val mine = ways[primary]
        val second = ways[other]
        if (mine == null || second == null || (!mine.isOpen && !second.isOpen)) return decision()
        if (!mine.isOpen) return move(other, WayReason.OTHER_LOST, now)
        note(second, now)
        if (!second.isOpen) {
            both = null
            isBothWeak = isWeakFor(mine.sample.score < rules.weak, now)
            return decision(opens = opens(other, mine, second, now))
        }
        val here = mine.sample
        val there = second.sample
        val both = both
        if (both == null) {
            isBothWeak = isWeakFor(false, now)
            if (isStalled(here) || there.isFlowing) {
                // Or the phone began to send there by itself: it lost the first way.
                this.both = Both(now, Goal.HELP)
            } else if ((here.score < rules.helped || here.predicted < rules.expectedWeak) && (helpEndedAt?.let { now - it >= 2_000 } != false) && there.score >= here.score + rules.margin) {
                this.both = Both(now, Goal.HELP)
            } else if (wantsReturn(other, now)) {
                this.both = Both(now, Goal.IMPROVE)
            }
            return decision()
        }
        val bad = isStalled(here) || here.score < rules.weak
        val good = !isStalled(here) && here.score >= rules.recoveredScore
        both.badSince = if (bad) both.badSince ?: now else null
        both.goodSince = if (good) both.goodSince ?: now else null
        isBothWeak = isWeakFor(here.score < rules.weak && there.score < rules.weak, now)
        val isLongEnough = now - both.since >= rules.overlap
        when (both.goal) {
            Goal.IMPROVE -> {
                if (there.isReady && isLongEnough && there.score >= rules.good) return move(other, WayReason.BETTER, now)
                if (bad) {
                    both.goal = Goal.HELP
                } else if (there.isFlowing && (now - both.since > 5_000 || there.score < rules.weak)) {
                    // It only looked good.
                    proof = minOf(proof * 2, rules.longestProof)
                    strongSince = null
                    stopHelp(now)
                }
            }
            Goal.HELP -> {
                val reason = if (isStalled(here)) WayReason.OTHER_STALLED else WayReason.OTHER_WEAK
                val rested = movedAt?.let { now - it >= rules.shortRest } != false
                if (there.isReady && isLongEnough && !isStalled(there)) {
                    val forced = both.badSince?.let { now - it >= rules.overlap } == true
                    if (forced && (rested || isStalled(here)) && there.score >= here.score + rules.margin) return move(other, if (isBothWeak) WayReason.BOTH_WEAK else reason, now)
                    // Nothing fails yet, but it is going down.
                    if (rested && here.predicted < rules.expectedWeak && there.predicted >= rules.good) return move(other, reason, now)
                }
                if (both.goodSince?.let { now - it >= rules.recovered } == true) {
                    stopHelp(now)
                } else if (now - both.since >= rules.longHelp && !isBothWeak) {
                    if (there.isReady && rested && there.score >= here.score + rules.margin) return move(other, WayReason.OTHER_WEAK, now)
                    if (here.score >= rules.weak) stopHelp(now)
                }
            }
        }
        return decision()
    }

    private fun decision(moved: WayReason? = null, opens: TransportKind? = null) =
        Decision(primary, if (both == null) setOf(primary) else setOf(TransportKind.TCP, TransportKind.GATT), opens, moved, isBothWeak)

    private fun move(to: TransportKind, reason: WayReason, now: Long): Decision {
        if (primary == preferred && returnedAt?.let { now - it < rules.mistake } == true) proof = minOf(proof * 2, rules.longestProof)
        if (to == preferred) returnedAt = now
        primary = to
        movedAt = now
        both = if (isBothWeak && reason != WayReason.OTHER_LOST) Both(now, Goal.HELP) else null
        strongSince = null
        helpEndedAt = null
        if (reason == WayReason.OTHER_LOST) {
            isBothWeak = false
            weakSince = null
        }
        return decision(reason)
    }

    private fun stopHelp(now: Long) {
        both = null
        helpEndedAt = now
    }

    private fun isStalled(sample: WaySample): Boolean =
        (sample.silence?.let { it >= rules.stall } == true) || sample.waiting >= rules.stall || sample.unacknowledged >= rules.pileUp

    private fun isWeakening(sample: WaySample): Boolean = sample.score < rules.weak || sample.predicted < rules.expectedWeak

    private fun isWeakFor(weak: Boolean, now: Long): Boolean {
        weakSince = if (weak) weakSince ?: now else null
        return weakSince?.let { now - it >= rules.bothWeak } == true
    }

    /** How long the preferred way has been strong while the sound is elsewhere. */
    private fun note(second: Way, now: Long) {
        strongSince = if (primary != preferred && second.isPossible && second.sample.score >= rules.strong) strongSince ?: now else null
    }

    private fun wantsReturn(to: TransportKind, now: Long): Boolean {
        if (to != preferred || isSaving || strongSince?.let { now - it >= proof } != true) return false
        return movedAt?.let { now - it >= rules.rest } != false
    }

    private fun opens(other: TransportKind, mine: Way, second: Way, now: Long): TransportKind? {
        if (!second.isPossible || (now - began < rules.standbyAfter && !isStalled(mine.sample) && !isWeakening(mine.sample))) return null
        if (isSaving && !isStalled(mine.sample) && mine.sample.score >= rules.good && mine.sample.predicted >= rules.weak) return null
        if (lastOpening?.let { now - it < openingPause } == true) return null
        lastOpening = now
        return other
    }
}
