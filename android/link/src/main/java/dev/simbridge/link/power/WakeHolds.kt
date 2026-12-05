package dev.simbridge.link.power

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import dev.simbridge.protocol.link.KeepAwake

/** One partial wake lock. A second [acquire] sets a new timeout; [release] without a lock does nothing. */
interface CpuLock {
    fun acquire(timeoutMs: Long)
    fun release()
}

class AndroidCpuLock(context: Context) : CpuLock {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimBridge:link").apply { setReferenceCounted(false) }

    @SuppressLint("WakelockTimeout") // WakeHolds always gives one
    override fun acquire(timeoutMs: Long) = try {
        lock.acquire(timeoutMs)
    } catch (_: RuntimeException) {
        // Not allowed: the work still runs, only perhaps later.
    }

    override fun release() = try {
        lock.release()
    } catch (_: RuntimeException) {
        // Its timeout was first.
    }
}

/**
 * The CPU stays awake while at least one hold is open, each for at most [limitMs] (`transport.md`: 30 s). Needs no timer:
 * the lock has a timeout of its own, and holds that are over their limit are dropped whenever anything happens here.
 * [elapsedMs] runs while the CPU sleeps, so that a forgotten hold cannot come back to life. Thread-safe.
 */
class WakeHolds(
    private val lock: CpuLock,
    private val elapsedMs: () -> Long,
    private val limitMs: Long = LIMIT_MS,
    /** A hold was not given back in time. */
    private val onOverLimit: () -> Unit = {},
) : KeepAwake {
    private class Held(val untilMs: Long)

    private val held = LinkedHashSet<Held>() // the oldest first
    private var lockUntilMs: Long? = null

    val open: Int get() = synchronized(this) { held.size }

    override fun begin(): KeepAwake.Hold {
        val mine: Held
        val late: Int
        synchronized(this) {
            val now = elapsedMs()
            late = dropLate(now)
            mine = Held(now + limitMs)
            held += mine
            val covered = lockUntilMs?.let { it - now } ?: 0
            if (covered < limitMs - SLACK_MS) { // not for each of many short holds
                lock.acquire(limitMs)
                lockUntilMs = now + limitMs
            }
        }
        repeat(late) { onOverLimit() }
        return KeepAwake.Hold { end(mine) }
    }

    private fun end(mine: Held) {
        val late = synchronized(this) {
            val late = dropLate(elapsedMs())
            if (held.remove(mine) || late > 0) shorten()
            late
        }
        repeat(late) { onOverLimit() }
    }

    private fun dropLate(now: Long): Int {
        var late = 0
        while (held.isNotEmpty() && held.first().untilMs <= now) {
            held.remove(held.first())
            late++
        }
        return late
    }

    /** Not longer than the holds that are left. */
    private fun shorten() {
        val until = lockUntilMs ?: return
        val needed = held.lastOrNull()?.untilMs
        if (needed == null) {
            lockUntilMs = null
            lock.release()
        } else if (until - needed >= SLACK_MS) {
            lock.acquire(needed - elapsedMs())
            lockUntilMs = needed
        }
    }

    companion object {
        const val LIMIT_MS = 30_000L
        private const val SLACK_MS = 2_000L
    }
}

/** Runs [action] with the CPU kept awake. */
inline fun <T> KeepAwake.during(action: () -> T): T {
    val hold = begin()
    try {
        return action()
    } finally {
        hold.close()
    }
}
