package dev.simbridge.protocol.link

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Calls [LinkServer.poll] when a deadline is due, and is idle when there is none. [executor] stands still while the CPU
 * sleeps, so a deadline may be noticed late: call [wake] whenever the phone was woken for us.
 */
class LinkTimer(
    private val server: LinkServer,
    private val executor: ScheduledExecutorService,
) : AutoCloseable {
    private var scheduled: ScheduledFuture<*>? = null
    private var closed = false

    init {
        server.onDeadlineAdded = ::arm
    }

    private fun arm() {
        synchronized(this) {
            // Read inside the lock: an older answer must not overwrite a newer, earlier deadline.
            val delay = server.nextDelayMs()
            scheduled?.cancel(false)
            scheduled = null
            if (closed || delay == null) return
            try {
                scheduled = executor.schedule(::wake, delay, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                closed = true
            }
        }
    }

    /** Does what is due now and waits for the rest. */
    fun wake() {
        server.poll()
        arm()
    }

    override fun close() {
        server.onDeadlineAdded = {}
        synchronized(this) {
            closed = true
            scheduled?.cancel(false)
        }
    }
}
