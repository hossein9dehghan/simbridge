package dev.simbridge.remote.audio

import dev.simbridge.protocol.link.TransportKind

/**
 * How good one way to the phone is now, from what passes over it anyway and a Ping now and then. Pure: the time is passed in. What cannot be seen is not
 * guessed: it then counts neither for nor against a way. A way is the kind of its control session: TCP, or GATT, whose sound goes over L2CAP.
 */
class WayMeter(val kind: TransportKind) {
    /** Of arrival, against the moment that its index stands for. */
    private class Arrival(val at: Long, val delay: Long)
    private class Count(val at: Long, val count: Int)
    private class Score(val at: Long, val value: Double)

    // From control.
    private var rtt: Double? = null
    private var missedPings = 0
    private var rssi: Double? = null
    private var breaks = ArrayList<Long>()

    // Of the sound connection that is open.
    private val arrivals = ArrayList<Arrival>()

    /** When it began to flow, null while it does not. */
    private var flowingSince: Long? = null
    private var lastArrival: Long? = null
    private var inTimeInARow = 0
    private var waiting = 0L
    private var unacknowledged = 0L
    private var dropped = 0
    private val drops = ArrayList<Count>()
    private val lates = ArrayList<Count>()
    private var report: AudioReport? = null
    private var reportAt: Long? = null
    private var lateInLastReport = 0L
    private var lag: Long? = null
    private var sentSinceFlow = false
    private val scores = ArrayList<Score>()

    // ------------------------------------------------------------ what happens

    /** The phone answered a Ping after this long; null: not in time. */
    fun pinged(ms: Long?) {
        if (ms == null) {
            missedPings++
            return
        }
        missedPings = 0
        // Worse counts sooner than better.
        rtt = rtt?.let { if (ms > it) (it + ms) / 2 else (it * 3 + ms) / 4 } ?: ms.toDouble()
    }

    /** Of the Bluetooth connection, in dBm. */
    fun signal(dBm: Int) {
        // 127 means "cannot be read".
        if (dBm !in -127..-1) return
        rssi = rssi?.let { it * 0.6 + dBm * 0.4 } ?: dBm.toDouble()
    }

    /** It broke while it was used. */
    fun broke(now: Long) {
        breaks += now
        breaks.removeAll { now - it > MEMORY }
    }

    /** A new sound connection on this way, or none any more. */
    fun opened() {
        quiet()
        flowingSince = null
        dropped = 0
        drops.clear()
        lates.clear()
    }

    /** Both sides send on it from now on, or not any more. */
    fun flows(on: Boolean, now: Long) {
        if (on == (flowingSince != null)) return
        flowingSince = if (on) now else null
        quiet()
        sentSinceFlow = false
        scores.clear()
    }

    private fun quiet() {
        arrivals.clear()
        lastArrival = null
        inTimeInARow = 0
        report = null
        reportAt = null
        lateInLastReport = 0
        lag = null
        waiting = 0
        unacknowledged = 0
    }

    fun arrived(index: Long, inTime: Boolean, now: Long) {
        // What was on its way when it stopped says nothing.
        if (flowingSince == null) return
        lastArrival = now
        arrivals += Arrival(now, now - Pcm.FRAME_MS * index)
        arrivals.removeAll { now - it.at > WINDOW }
        inTimeInARow = if (inTime) inTimeInARow + 1 else 0
        if (!inTime) lates += Count(now, 1)
    }

    /**
     * [waitingMs]: how long the oldest frame waits that this side has not handed over. [unacknowledgedMs]: how much sound is on its way, as far as the
     * transport tells. [dropped]: frames given up since the connection opened.
     */
    fun sending(waitingMs: Long, unacknowledgedMs: Long, dropped: Int, sent: Boolean, now: Long) {
        waiting = waitingMs
        unacknowledged = unacknowledgedMs
        if (sent) sentSinceFlow = true
        if (dropped > this.dropped) drops += Count(now, dropped - this.dropped)
        this.dropped = dropped
    }

    /** [index]: what this side sends now. */
    fun reported(new: AudioReport, index: Long?, now: Long) {
        val before = report
        lateInLastReport = if (before == null) new.late else (new.late - before.late) and 0xffffffffL
        if (before != null && lateInLastReport > 0) lates += Count(now, minOf(lateInLastReport, 1000).toInt())
        report = new
        reportAt = now
        // Includes the way of the report itself.
        lag = if (new.last != null && index != null) maxOf(0, index - new.last) * Pcm.FRAME_MS else null
    }

    // ------------------------------------------------------------ what it means

    /** How long nothing has come while it flows, whoever is the reason. Null while it does not flow. */
    fun silence(now: Long): Long? = flowingSince?.let { now - maxOf(lastArrival ?: it, it) }

    /** [speaks]: the phone is known to send sound now (on some way). */
    fun sample(speaks: Boolean, now: Long): WaySample {
        arrivals.removeAll { now - it.at > WINDOW }
        drops.removeAll { now - it.at > WINDOW }
        lates.removeAll { now - it.at > WINDOW }
        breaks.removeAll { now - it > MEMORY }
        var sample = WaySample(
            roundTrip = rtt?.toLong(), missedPings = missedPings, signal = rssi?.let { Math.round(it).toInt() }, breaks = breaks.size, waiting = waiting, unacknowledged = unacknowledged,
            dropped = drops.sumOf { it.count }, late = lates.sumOf { it.count }, lag = lag.takeIf { reportAt?.let { now - it < 2_000 } == true }, isFlowing = flowingSince != null,
            silence = if (speaks) silence(now) else null, isReady = isReady(now),
            jitter = if (arrivals.size < 10) null else arrivals.map { it.delay }.sorted().let { it[it.size - 1 - it.size / 50] - it[0] }, // nearly the latest: the worst moment is what is heard
        )
        val score = sample.immediateScore()
        if (scores.lastOrNull()?.let { now - it.at >= 200 } != false) scores += Score(now, score)
        scores.removeAll { now - it.at > TREND }
        sample = sample.copy(score = score, predicted = predicted(score))
        return sample
    }

    /** Enough has come in time, here and, as far as it says so, at the phone, that this way alone would do. */
    private fun isReady(now: Long): Boolean {
        val since = flowingSince ?: return false
        if (now - since < 300 || inTimeInARow < 12) return false
        if (!sentSinceFlow) return true
        // A phone that does not report, or that is quiet about it, is believed after a moment.
        val report = report
        val at = reportAt
        if (report == null || at == null || now - at >= 2_000) return now - since >= 1_500
        return report.received > 0 && lateInLastReport == 0L
    }

    /** In two seconds, if it goes on as in the last three. Only for the worse. */
    private fun predicted(score: Double): Double {
        if (scores.size < 6 || scores.last().at - scores.first().at < 1_000) return score
        val times = scores.map { (it.at - scores.first().at) / 1000.0 }
        val meanTime = times.average()
        val meanValue = scores.map { it.value }.average()
        val spread = times.sumOf { (it - meanTime) * (it - meanTime) }
        if (spread <= 0) return score
        val slope = times.indices.sumOf { (times[it] - meanTime) * (scores[it].value - meanValue) } / spread
        return maxOf(0.0, score + minOf(0.0, slope) * 2)
    }

    private companion object {
        /** What is kept of frames and frames' troubles. */
        const val WINDOW = 2_000L

        /** Of the score, for where it goes. */
        const val TREND = 3_000L

        /** A break counts for this long. */
        const val MEMORY = 600_000L
    }
}

/** One look at a way. Times in ms. */
data class WaySample(
    /** 0 to 100: how well it carries sound now. */
    val score: Double = 0.0,
    /** The same in two seconds, if it goes on like that. Never larger than [score]. */
    val predicted: Double = 0.0,
    val roundTrip: Long? = null,
    val missedPings: Int = 0,
    /** How unevenly frames came in the last 2 s. */
    val jitter: Long? = null,
    /** Frames too late, here or at the phone, in the last 2 s. */
    val late: Int = 0,
    val dropped: Int = 0,
    /** How long the oldest frame waits to be sent. */
    val waiting: Long = 0,
    /** How much sound the phone has not acknowledged, as far as the transport tells. */
    val unacknowledged: Long = 0,
    /** How far behind what the phone has is. */
    val lag: Long? = null,
    /** Since when nothing has come although the phone speaks and this way flows. */
    val silence: Long? = null,
    /** dBm, Bluetooth only. */
    val signal: Int? = null,
    /** In the last 10 minutes. */
    val breaks: Int = 0,
    val isFlowing: Boolean = false,
    /** It could carry the sound alone. */
    val isReady: Boolean = false,
) {
    val level: WayLevel get() = WayLevel.of(score)

    /** What each thing that is known takes away. The SIM phone's sound comes in groups of 60 ms: that much is not jitter. */
    internal fun immediateScore(): Double {
        fun loss(value: Long?, from: Double, to: Double, most: Double) = if (value == null) 0.0 else ramp(value.toDouble(), from, to) * most
        var score = 100.0
        score -= loss(roundTrip, 120.0, 800.0, 45.0)
        score -= minOf(missedPings, 3) * 20.0
        score -= loss(jitter, 90.0, 300.0, 45.0)
        score -= loss(waiting, 60.0, 300.0, 50.0)
        score -= loss(unacknowledged, 100.0, 300.0, 60.0)
        score -= loss(lag, 200.0, 600.0, 40.0)
        score -= loss(silence, 120.0, 500.0, 70.0)
        score -= ramp((late + dropped).toDouble(), 0.0, 20.0) * 50
        if (signal != null) score -= ramp(-signal.toDouble(), 82.0, 100.0) * 45
        score -= minOf(breaks, 4) * 6.0
        return maxOf(0.0, score)
    }

    companion object {
        fun ramp(value: Double, from: Double, to: Double): Double = ((value - from) / (to - from)).coerceIn(0.0, 1.0)
    }
}

/** For people, from the worst to the best. */
enum class WayLevel {
    BAD, WEAK, FAIR, STRONG;

    companion object {
        fun of(score: Double): WayLevel = when {
            score >= 75 -> STRONG
            score >= 50 -> FAIR
            score >= 30 -> WEAK
            else -> BAD
        }
    }
}
