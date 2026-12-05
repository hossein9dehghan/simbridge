package dev.simbridge.shell

/**
 * Whether a call's sound goes on: when the last frames came and went, and how long it has been nothing but zeros. Times and levels only. Fed by the threads
 * that move the sound, read by another one. No Android classes.
 */
internal class CallPulse(private val nowMs: () -> Long) {
    private var heardMs = nowMs()
    private var saidMs = heardMs
    private var zeroMs: Long? = null
    private var strayMs: Long? = null

    /** Since [restart]: frames with something in them, frames that went into the call, the longest time of zeros, the loudest of each direction. */
    @get:Synchronized var live = 0
        private set

    @get:Synchronized var said = 0
        private set

    @get:Synchronized var zeros = 0L
        private set

    @get:Synchronized var loudest = NOTHING_DB
        private set

    @get:Synchronized var voice = NOTHING_DB
        private set

    @get:Synchronized val quietMs get() = nowMs() - heardMs

    @get:Synchronized val stuckMs get() = nowMs() - saidMs

    @get:Synchronized val zeroRunMs get() = zeroMs?.let { nowMs() - it } ?: 0

    @get:Synchronized val strayRunMs get() = strayMs?.let { nowMs() - it } ?: 0

    /** The counts begin again, and nothing is late yet. */
    @Synchronized
    fun restart() {
        heardMs = nowMs()
        saidMs = heardMs
        zeroMs = null
        strayMs = null
        live = 0
        said = 0
        zeros = 0
        loudest = NOTHING_DB
        voice = NOTHING_DB
    }

    /** One frame of the other party, its loudest sample. */
    @Synchronized
    fun heard(db: Int) {
        heardMs = nowMs()
        loudest = maxOf(loudest, db)
        if (db > ZERO_DB) {
            live++
            zeroMs = null
        } else {
            if (zeroMs == null) zeroMs = heardMs
            zeros = maxOf(zeros, zeroRunMs)
        }
    }

    /** One frame was taken for the call. */
    @Synchronized
    fun said(db: Int) {
        saidMs = nowMs()
        said++
        voice = maxOf(voice, db)
    }

    /** Where those frames go to. */
    @Synchronized
    fun goes(toCall: Boolean) {
        if (toCall) strayMs = null else if (strayMs == null) strayMs = nowMs()
    }

    companion object {
        /** Below one step of 16 bit. */
        const val ZERO_DB = -90
        const val NOTHING_DB = -120
    }
}

/**
 * Some methods while they are tried or used: what is wrong with the call because of them. [zerosBefore]: the longest time of zeros that came without them; null: the call was not heard
 * without them, and a call that is dialled may be nothing but zeros. One thread. No Android classes.
 */
internal class Trial(var methods: SilenceMethods, private val pulse: CallPulse, private val zerosBefore: Long?, private val nowMs: () -> Long) {
    private val zeroLimit = if (zerosBefore == null) ZERO_MOST_MS else (2 * zerosBefore + ZERO_MORE_MS).coerceIn(ZERO_MS, ZERO_MOST_MS)
    private val undone = ArrayDeque<Long>()
    private var refused = false

    /** They are in force since then. */
    var sinceMs: Long? = null
        private set

    fun refused() {
        refused = true
    }

    /** Somebody else had undone it. */
    fun undone() {
        val now = nowMs()
        while (undone.isNotEmpty() && now - undone.first() >= FIGHT_MS) undone.removeFirst()
        undone.addLast(now)
    }

    fun applied() {
        if (sinceMs == null) again()
    }

    /** The sound begins again, or the call is another one now: what is late is not their fault. */
    fun again() {
        sinceMs = nowMs()
        pulse.restart()
    }

    /** The other party has answered. */
    var answered = false

    private val mayBeZero get() = zerosBefore == null && pulse.live == 0 && !answered

    fun fault(): Fault? = when {
        refused -> Fault.REFUSED
        sinceMs == null -> null
        undone.size >= FIGHT -> Fault.FOUGHT
        pulse.quietMs >= DEAD_MS || (!mayBeZero && pulse.zeroRunMs >= zeroLimit) -> Fault.NO_SOUND
        pulse.stuckMs >= DEAD_MS || pulse.strayRunMs >= DEAD_MS -> Fault.NO_VOICE
        else -> null
    }

    /** The call went on with them for long enough to say so. */
    val isGood get() = sinceMs?.let { nowMs() - it >= GOOD_MS } == true && pulse.live >= GOOD_FRAMES && pulse.said >= GOOD_FRAMES

    companion object {
        /** The test phone delivers in pieces of 60 ms; a route that changes takes some hundred. */
        const val DEAD_MS = 1_000L
        const val ZERO_MS = 1_500L
        const val ZERO_MOST_MS = 6_000L
        const val ZERO_MORE_MS = 500L
        const val FIGHT = 3
        const val FIGHT_MS = 4_000L
        const val GOOD_MS = 4_000L
        const val GOOD_FRAMES = 50
    }
}
