package dev.simbridge.link.sleep

import java.util.PriorityQueue
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * A phone whose CPU sleeps, on one thread and without real time. [elapsed] always runs (elapsedRealtime), [uptime] and
 * every executor only while something keeps the CPU awake. Without a wake lock it sleeps the moment a wake-up's own code
 * has returned: what that code left in an executor stays there until the next wake-up. Android is rarely that strict.
 */
class SimCpu {
    var elapsed = 1_000_000_000L
        private set
    var uptime = 400_000_000L
        private set

    private class Due(val at: Long, val order: Long, val action: () -> Unit) : Comparable<Due> {
        override fun compareTo(other: Due) = compareValuesBy(this, other, { it.at }, { it.order })
    }

    private var order = 0L
    private val tasks = PriorityQueue<Due>() // by uptime
    private val world = PriorityQueue<Due>() // by elapsed: the radio and the iPhone do not sleep
    private var screenUntil = 0L // uptime

    /** The one wake lock. */
    var lockUntil = 0L
        private set
    private var lockSince = 0L

    /** Longest time that the lock was held in one piece, without anybody asking for more. */
    var acquired = 0
        private set
    var longestLockMs = 0L
        private set
    val locked get() = lockUntil > uptime
    val awake get() = locked || screenUntil > uptime

    fun acquire(timeoutMs: Long) {
        if (!locked) lockSince = uptime
        acquired++
        lockUntil = uptime + timeoutMs
    }

    fun release() {
        if (locked) longestLockMs = maxOf(longestLockMs, uptime - lockSince)
        lockUntil = 0
    }

    /** The user looks at the phone. */
    fun screenOn(ms: Long) {
        screenUntil = maxOf(screenUntil, uptime + ms)
        pass(0)
    }

    /** Something outside the CPU happens after [delayMs], also while it sleeps. */
    fun outside(delayMs: Long, action: () -> Unit) {
        world += Due(elapsed + delayMs, order++, action)
    }

    /** Android calls us, from sleep or not. It sleeps again when [callback] returns, unless we hold a lock. */
    fun wakeUp(callback: () -> Unit) {
        callback()
        pass(0)
    }

    fun pass(ms: Long) {
        val end = elapsed + ms
        while (true) {
            val outside = world.peek()
            if (outside != null && outside.at <= elapsed) {
                world.poll()
                outside.action()
                continue
            }
            val until = minOf(end, outside?.at ?: Long.MAX_VALUE)
            if (!awake) {
                if (locksEnded()) continue
                if (elapsed >= end) return
                elapsed = until
                continue
            }
            val task = tasks.peek()
            if (task != null && task.at <= uptime) {
                tasks.poll()
                task.action()
                continue
            }
            if (elapsed >= end) return
            val step = listOfNotNull(
                until - elapsed, task?.let { it.at - uptime }, (lockUntil - uptime).takeIf { it > 0 }, (screenUntil - uptime).takeIf { it > 0 },
            ).min()
            elapsed += step
            uptime += step
        }
    }

    private fun locksEnded(): Boolean {
        if (lockUntil != 0L) {
            longestLockMs = maxOf(longestLockMs, lockUntil - lockSince)
            lockUntil = 0
        }
        return false
    }

    /** What executors still have to do, that is, what sleep is holding up. */
    val stuck get() = tasks.size

    /** What dies with it: its executors' tasks and its wake lock. */
    class Process {
        var dead = false
    }

    fun executor(process: Process = Process()): ScheduledExecutorService = Executor(process)

    private inner class Executor(private val process: Process) : AbstractExecutorService(), ScheduledExecutorService {
        private var down = false

        override fun execute(command: Runnable) {
            schedule(command, 0, TimeUnit.MILLISECONDS)
        }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            if (down) throw java.util.concurrent.RejectedExecutionException()
            val future = Future()
            tasks += Due(uptime + unit.toMillis(delay), order++) { if (!future.isCancelled && !process.dead) command.run() }
            return future
        }

        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit) = throw UnsupportedOperationException()
        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit) = throw UnsupportedOperationException()
        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit) = throw UnsupportedOperationException()
        override fun shutdown() {
            down = true
        }

        override fun shutdownNow(): List<Runnable> = emptyList<Runnable>().also { down = true }
        override fun isShutdown() = down
        override fun isTerminated() = down
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private class Future : ScheduledFuture<Any> {
        private var cancelled = false
        override fun compareTo(other: Delayed) = 0
        override fun getDelay(unit: TimeUnit) = 0L
        override fun cancel(mayInterruptIfRunning: Boolean) = true.also { cancelled = true }
        override fun isCancelled() = cancelled
        override fun isDone() = cancelled
        override fun get(): Any? = null
        override fun get(timeout: Long, unit: TimeUnit): Any? = null
    }
}
