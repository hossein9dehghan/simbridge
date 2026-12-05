package dev.simbridge.link.audio

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Finds what comes back of the own voice in the other party's sound: an echo of the network or of the phone at the other end, which a [Leveler] would make as loud as speech. From the
 * levels alone, 20 ms each: where the way back takes the same time and the same loss for several seconds it is an echo, and a frame that is not louder than it should be is one.
 * Who speaks louder than that is heard, also while the own voice runs. It comes and goes softly: sound that is cut frame by frame crackles. One thread. Keeps levels only.
 */
class EchoGuard {
    /** How long the way back is, in frames, and what is lost on it, in dB; null: nothing comes back, as far as it is known. */
    var lag: Int? = null
        private set
    var lossDb = 0.0
        private set

    /** How much lower the last frame should be, 0 to [MOST_DB]. */
    var duckDb = 0.0
        private set

    /** A way that was found, and how often again. */
    private var candidate = -1
    private var found = 0

    private val ups = DoubleArray(RING) { FLOOR }
    private var at = 0
    private var pending = ArrayDeque<Double>()

    // Of each lag, sinking slowly: weight, levels, their squares and products.
    private val w = DoubleArray(LAGS)
    private val u = DoubleArray(LAGS)
    private val d = DoubleArray(LAGS)
    private val uu = DoubleArray(LAGS)
    private val dd = DoubleArray(LAGS)
    private val ud = DoubleArray(LAGS)
    private var frames = 0
    private var missing = 0

    /** A frame of the own voice is played into the call. */
    fun up(peakDb: Double) {
        pending.addLast(max(FLOOR, peakDb))
        while (pending.size > WAITING) pending.removeFirst()
    }

    /** A frame of the other party's sound, which is as long after the one before. True: it looks like an echo; [duckDb] is what to do about it. */
    fun down(peakDb: Double): Boolean {
        val echo = isEcho(peakDb)
        duckDb = if (echo) minOf(MOST_DB, duckDb + IN) else maxOf(0.0, duckDb - OUT)
        return echo
    }

    private fun isEcho(peakDb: Double): Boolean {
        val level = max(FLOOR, peakDb)
        at = (at + 1) % RING
        ups[at] = pending.removeFirstOrNull() ?: FLOOR
        learn(level)
        if (++frames % LOOK == 0) look()
        val way = lag ?: return false
        var own = FLOOR
        for (l in max(0, way - EARLIER)..min(LAGS - 1 + LATER, way + LATER)) own = max(own, upAt(l))
        // What is known stays known while somebody else speaks, until the own voice is loud and nothing comes back.
        val here = upAt(way)
        if (here > LOUD_DB) {
            missing = max(0, missing + if (level < here - lossDb - GONE_DB) 1 else -1)
            if (missing > GONE) {
                lag = null
                for (sum in listOf(w, u, d, uu, dd, ud)) sum.fill(0.0)
                return false
            }
        }
        return own > OWN_DB && level < own - lossDb + ABOVE_DB
    }

    private fun upAt(lag: Int) = ups[(at - lag + 2 * RING) % RING]

    private fun learn(level: Double) {
        // Only while the own voice runs, or ran: two that are silent are alike too.
        var heard = false
        for (l in 0 until LAGS) if (upAt(l) > OWN_DB) heard = true
        if (!heard) return
        for (l in 0 until LAGS) {
            val own = upAt(l)
            w[l] = w[l] * KEEP + 1
            u[l] = u[l] * KEEP + own
            d[l] = d[l] * KEEP + level
            uu[l] = uu[l] * KEEP + own * own
            dd[l] = dd[l] * KEEP + level * level
            ud[l] = ud[l] * KEEP + own * level
        }
    }

    private fun look() {
        var best = -1
        var like = 0.0
        for (l in 0 until LAGS) {
            val alike = alike(l)
            if (alike > like) {
                like = alike
                best = l
            }
        }
        if (best < 0 || best > LAGS - 1 - NEAR || like < ALIKE || (lag != null && missing > DOUBT)) return
        // The same way for a second: in a conversation it is another one each time.
        found = if (candidate >= 0 && kotlin.math.abs(best - candidate) <= NEAR) found + 1 else 0
        candidate = best
        if (lag == null && found < FOUND) return
        if (lag == null) missing = 0
        lag = best
        // The line through both, at the loudness of a voice: what is said meanwhile lifts the quiet end of it, not the loud one.
        val mean = u[best] / w[best]
        val slope = ((ud[best] / w[best] - mean * d[best] / w[best]) / (uu[best] / w[best] - mean * mean)).coerceIn(0.0, 1.2)
        val loud = mean + sqrt(max(0.0, uu[best] / w[best] - mean * mean))
        lossDb = loud - (d[best] / w[best] + slope * (loud - mean))
    }

    private fun alike(l: Int): Double {
        if (w[l] < ENOUGH) return 0.0
        val mu = u[l] / w[l]
        val md = d[l] / w[l]
        val vu = uu[l] / w[l] - mu * mu
        val vd = dd[l] / w[l] - md * md
        if (vu < VARIED || vd < VARIED) return 0.0
        return (ud[l] / w[l] - mu * md) / sqrt(vu * vd)
    }

    private companion object {
        const val FLOOR = -75.0

        /** 1.5 s there and back. */
        const val LAGS = 75
        const val RING = 100
        const val LOOK = 10
        const val WAITING = 10

        /** The own voice. */
        const val OWN_DB = -40.0
        const val LOUD_DB = -25.0

        /** So much quieter than it would come back, in so many frames more than not. */
        const val GONE_DB = 14.0
        const val GONE = 60
        const val DOUBT = 8
        const val ENOUGH = 120.0
        const val VARIED = 25.0
        const val ALIKE = 0.65

        /** About 8 s. */
        const val KEEP = 0.9975

        /** The echo is smeared, and frames come two at a time. */
        const val EARLIER = 3
        const val LATER = 5
        const val NEAR = 2
        const val FOUND = 5

        /** In dB for a frame: in an eighth of a second, and out in a quarter. */
        const val IN = 4.0
        const val OUT = 2.0
        const val MOST_DB = 24.0
        const val ABOVE_DB = 8.0
    }
}
