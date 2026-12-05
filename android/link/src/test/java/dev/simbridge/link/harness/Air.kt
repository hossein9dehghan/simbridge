package dev.simbridge.link.harness

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream

/**
 * How slow a radio is: at most [bytes] per connection event, one event every [intervalMs], none during a stall. Both
 * directions of a connection have their own events. [bytes] 0 = no limit.
 */
internal class Air(@Volatile var bytes: Int = 0, @Volatile var intervalMs: Long = 30) {
    @Volatile
    private var stalledUntil = 0L

    fun stall(ms: Long) {
        stalledUntil = System.nanoTime() + ms * 1_000_000
    }

    private val limited get() = bytes > 0 || System.nanoTime() < stalledUntil

    /** Waits for the next event and tells how many bytes fit into it. */
    private fun event(): Int {
        Thread.sleep(if (bytes > 0) intervalMs else 1)
        while (true) {
            val rest = (stalledUntil - System.nanoTime()) / 1_000_000
            if (rest <= 0) break
            Thread.sleep(minOf(rest, 20))
        }
        return if (bytes > 0) bytes else Int.MAX_VALUE
    }

    /**
     * What is written waits in a buffer of [bufferBytes], as in the socket to the Bluetooth stack; a full one blocks.
     * [flushWaits]: flush returns when it is empty, as Android's does.
     */
    fun output(out: OutputStream, bufferBytes: Int = 8_192, flushWaits: Boolean = true): OutputStream = Output(out, bufferBytes, flushWaits)

    fun input(stream: InputStream): InputStream = Input(stream)

    private inner class Output(out: OutputStream, private val capacity: Int, private val flushWaits: Boolean) : FilterOutputStream(out) {
        private val lock = Object()
        private val waiting = ArrayDeque<ByteArray>()
        private var size = 0
        private var failed = false
        private var sender: Thread? = null

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) = guarded {
            if (size == 0 && !limited) {
                out.write(b, off, len)
                return@guarded
            }
            while (size > 0 && size + len > capacity && !failed) lock.wait()
            if (failed) throw IOException("closed")
            waiting.addLast(b.copyOfRange(off, off + len))
            size += len
            if (sender == null) sender = Thread(::send, "harness-air").apply { isDaemon = true; start() }
            lock.notifyAll()
        }

        override fun flush() = guarded {
            if (flushWaits) while (size > 0 && !failed) lock.wait()
            out.flush()
        }

        private fun guarded(action: () -> Unit) = synchronized(lock) {
            try {
                action()
            } catch (_: InterruptedException) {
                throw InterruptedIOException()
            }
        }

        private fun send() {
            try {
                while (true) {
                    synchronized(lock) { while (size == 0) lock.wait() }
                    var room = event()
                    synchronized(lock) {
                        while (room > 0 && waiting.isNotEmpty()) {
                            val first = waiting.removeFirst()
                            val n = minOf(room, first.size)
                            out.write(first, 0, n)
                            room -= n
                            size -= n
                            if (n < first.size) waiting.addFirst(first.copyOfRange(n, first.size))
                        }
                        out.flush()
                        lock.notifyAll()
                    }
                }
            } catch (_: Exception) {
                synchronized(lock) {
                    failed = true
                    lock.notifyAll()
                }
            }
        }
    }

    private inner class Input(stream: InputStream) : FilterInputStream(stream) {
        private var room = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!limited) return super.read(b, off, len)
            if (room <= 0) room = event()
            return super.read(b, off, minOf(len, room)).also { if (it > 0) room -= it }
        }
    }
}
