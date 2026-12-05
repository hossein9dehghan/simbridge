package dev.simbridge.link.power

import dev.simbridge.protocol.link.KeepAwake
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Executors stand still while the CPU sleeps. This one keeps it awake from the moment an action is handed over until it
 * has run, also for a delay of up to [maxHeldDelayMs]; a longer delay may be stretched by sleep. Only [execute] and
 * [schedule] of a Runnable are used, and nothing that was scheduled is cancelled.
 */
internal class AwakeExecutor(
    private val inner: ScheduledExecutorService,
    private val awake: KeepAwake,
    private val maxHeldDelayMs: Long,
) : ScheduledExecutorService by inner {
    override fun execute(command: Runnable) = holding { inner.execute(it(command)) }

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        if (unit.toMillis(delay) <= maxHeldDelayMs) holding { inner.schedule(it(command), delay, unit) }
        else inner.schedule({ awake.during(command::run) }, delay, unit)

    private fun <T> holding(start: ((Runnable) -> Runnable) -> T): T {
        val hold = awake.begin()
        try {
            return start { command ->
                Runnable {
                    try {
                        command.run()
                    } finally {
                        hold.close()
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            hold.close() // shutting down
            throw e
        }
    }
}
