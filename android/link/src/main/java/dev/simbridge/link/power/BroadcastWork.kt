package dev.simbridge.link.power

import dev.simbridge.protocol.link.KeepAwake
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The hand-over from a broadcast to our own threads. Android keeps the CPU awake only until the receiver returns, so it
 * is kept awake from before that until the work says that it is over, whatever happens to it.
 */
internal class BroadcastWork(private val awake: KeepAwake, private val worker: Executor) {
    /** Runs [action] on the worker. It must call `end`, at the latest after its last step; [done] then runs, once. */
    fun begin(done: () -> Unit, action: (end: () -> Unit) -> Unit) {
        val hold = awake.begin()
        val ended = AtomicBoolean()
        val end = {
            if (ended.compareAndSet(false, true)) {
                try {
                    done()
                } finally {
                    hold.close()
                }
            }
        }
        try {
            worker.execute {
                try {
                    action(end)
                } catch (_: Exception) {
                    end() // may quote user data: not logged
                }
            }
        } catch (_: RejectedExecutionException) {
            end()
        }
    }
}
