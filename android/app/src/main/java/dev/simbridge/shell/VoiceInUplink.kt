package dev.simbridge.shell

import dev.simbridge.link.audio.EchoGuard

/**
 * Whether the voice that is played into a call is in what this phone says it sends (`VOICE_UPLINK`), from the levels of 20 ms each: first where it is (the way there takes the same time
 * and loses the same, [found]), then whether it is still there after something was changed ([mark], [stays]). Keeps levels only. No Android classes.
 */
internal class VoiceInUplink {
    private val guard = EchoGuard()
    private val pending = ArrayDeque<Double>()

    /** The newest first. */
    private val said = ArrayDeque<Double>()
    private var lag = -1
    private var loss = 0.0
    private var marked = false
    private var there = 0

    /** Frames of a voice since the beginning or [mark]. */
    @get:Synchronized var loud = 0
        private set

    @get:Synchronized val found get() = lag >= 0

    /** Null: not enough was said. */
    @get:Synchronized val stays: Boolean?
        get() = when {
            !marked || loud < FEW -> null
            there == 0 -> false
            loud < MANY -> null
            else -> there >= loud * SHARE
        }

    /** One frame was played into the call, its loudest sample. */
    @Synchronized
    fun said(db: Int) {
        guard.up(db.toDouble())
        pending.addLast(db.toDouble())
        while (pending.size > WAITING) pending.removeFirst()
    }

    /** One frame of what the phone sends. */
    @Synchronized
    fun uplink(db: Int) {
        said.addFirst(pending.removeFirstOrNull() ?: NOTHING)
        if (said.size > RING) said.removeLast()
        guard.down(db.toDouble())
        if (!marked) {
            lag = guard.lag ?: -1
            loss = guard.lossDb
            if (said.first() > LOUD_DB) loud++
            return
        }
        if (said.size <= lag + NEAR) return
        val around = (maxOf(0, lag - NEAR)..lag + NEAR).map { said[it] }
        if (around.min() <= LOUD_DB) return // where a word begins or ends it may be anything
        loud++
        if (db >= around.max() - loss - LESS_DB) there++
    }

    /** From here on the question is whether what was found is still there. */
    @Synchronized
    fun mark() {
        marked = true
        loud = 0
        there = 0
        said.clear()
    }

    private companion object {
        const val NOTHING = -120.0
        const val LOUD_DB = -40.0
        const val LESS_DB = 14.0
        const val NEAR = 2
        const val RING = 100
        const val WAITING = 10
        const val FEW = 20
        const val MANY = 50
        const val SHARE = 0.6
    }
}
