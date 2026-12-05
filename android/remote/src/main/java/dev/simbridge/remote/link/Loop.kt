package dev.simbridge.remote.link

import dev.simbridge.protocol.link.KeepAwake
import dev.simbridge.protocol.link.LinkClock
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Where the link of the second phone lives: one thread, one action after another, and the time that counts for it. The time stands still while the
 * CPU sleeps (`transport.md`, "Sleeping phones"), so no deadline can pass while nobody could have acted.
 */
interface Loop {
    fun nowMs(): Long

    /** From any thread. */
    fun post(action: () -> Unit)

    /** From any thread. [action] runs after [delayMs] of awake time, unless it was cancelled before. */
    fun later(delayMs: Long, action: () -> Unit): Timer

    fun interface Timer {
        /** Any number of times. */
        fun cancel()
    }
}

/**
 * [executor] must have one thread. [keepAwake] holds the CPU from the moment something is handed over until it has run. A delay may be stretched by sleep:
 * nothing that has to happen then depends on one.
 */
class ThreadLoop(private val executor: ScheduledExecutorService, private val clock: LinkClock, private val keepAwake: KeepAwake = KeepAwake.NONE) : Loop {
    override fun nowMs(): Long = clock.nowMs()

    override fun post(action: () -> Unit) {
        run(0, action)
    }

    override fun later(delayMs: Long, action: () -> Unit): Loop.Timer = run(delayMs, action)

    private fun run(delayMs: Long, action: () -> Unit): Loop.Timer {
        val hold = if (delayMs <= 0) keepAwake.begin() else null
        return try {
            val future = executor.schedule(
                {
                    val mine = hold ?: keepAwake.begin()
                    try {
                        action()
                    } catch (_: Exception) {
                        // May quote user data: not logged. What follows goes on.
                    } finally {
                        mine.close()
                    }
                },
                maxOf(0, delayMs), TimeUnit.MILLISECONDS,
            )
            Loop.Timer {
                if (future.cancel(false)) hold?.close()
            }
        } catch (_: RejectedExecutionException) {
            hold?.close() // shutting down
            Loop.Timer {}
        }
    }
}

/** One timer that is set again and again. */
internal class Deadline(private val loop: Loop, private val action: () -> Unit) {
    private var at: Long? = null
    private var timer: Loop.Timer? = null

    /** Null: none. An earlier timer stays: it fires, finds nothing due, and is set again by its owner. */
    fun set(deadlineMs: Long?) {
        if (deadlineMs == at) return
        cancel()
        if (deadlineMs == null) return
        at = deadlineMs
        timer = loop.later(deadlineMs - loop.nowMs()) {
            if (at == deadlineMs) {
                at = null
                timer = null
                action()
            }
        }
    }

    fun cancel() {
        timer?.cancel()
        timer = null
        at = null
    }
}
