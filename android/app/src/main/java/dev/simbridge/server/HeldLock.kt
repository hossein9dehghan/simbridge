package dev.simbridge.server

import java.nio.channels.FileChannel
import java.nio.channels.FileLock

/**
 * A lock on a whole file that can really be let go. Holding on to the channel alone is not enough on Android: its table of locks knows the [FileLock] only weakly
 * (the strong set of JDK-8166253 is not in libcore), so after a garbage collection closing the channel releases nothing; and a FileOutputStream made from a
 * descriptor does not close that descriptor. The process then keeps the lock until it ends. Seen on the test phone on 2026-11-24: the new server waited its 2 s for the
 * old one's lock in vain, 80 s later (a fresh lock) it got it. No Android classes.
 */
internal class HeldLock private constructor(private val lock: FileLock, private val channel: FileChannel, private val closeFd: () -> Unit) {
    /** Others can have it at once. Closing the descriptor is the second way: POSIX drops a process's locks with it. */
    fun release() {
        runCatching { lock.release() }
        runCatching { channel.close() }
        runCatching(closeFd)
    }

    /** Over the old content. */
    fun write(text: String) {
        channel.truncate(0)
        channel.position(0)
        channel.write(java.nio.ByteBuffer.wrap(text.toByteArray()))
    }

    companion object {
        /** [take] answers null while somebody else has it; it may wait. Null: not got, everything is closed. */
        fun take(channel: FileChannel, closeFd: () -> Unit, take: (FileChannel) -> FileLock? = { it.tryLock() }): HeldLock? {
            val lock = take(channel)
            if (lock != null) return HeldLock(lock, channel, closeFd)
            runCatching { channel.close() }
            runCatching(closeFd)
            return null
        }
    }
}
