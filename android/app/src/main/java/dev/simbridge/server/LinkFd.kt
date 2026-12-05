package dev.simbridge.server

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * A connected Unix socket with timeouts. Uses poll(2) instead of socket options, because SELinux
 * does not let the shell domain set options on a socket made by the app.
 *
 * [close] only shuts the connection down; [release] frees the descriptor and must run when no
 * other thread can be using it any more, so that a reused number is never touched.
 */
internal class LinkFd(private val pfd: ParcelFileDescriptor) : ByteLink {
    private val fd: FileDescriptor get() = pfd.fileDescriptor

    override fun read(buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int = wrap {
        poll(OsConstants.POLLIN, timeoutMs)
        val n = Os.read(fd, buf, off, len)
        if (n == 0) -1 else n
    }

    override fun write(bytes: ByteArray, timeoutMs: Long) = wrap {
        var off = 0
        while (off < bytes.size) {
            // Writable means most of the buffer is free, so this small write does not block.
            poll(OsConstants.POLLOUT, timeoutMs)
            off += Os.write(fd, bytes, off, bytes.size - off)
        }
    }

    /** Blocks until the peer or [close] ends the connection. Does not read anything. */
    fun awaitEnd() {
        val p = StructPollfd().also {
            it.fd = fd
            it.events = 0 // POLLHUP and POLLERR are always reported
        }
        while (true) {
            try {
                if (Os.poll(arrayOf(p), -1) > 0) return
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINTR) return
            }
        }
    }

    override fun close() {
        runCatching { Os.shutdown(fd, OsConstants.SHUT_RDWR) }
    }

    fun release() {
        close()
        runCatching { pfd.close() }
    }

    private fun poll(events: Int, timeoutMs: Long) {
        val p = StructPollfd().also {
            it.fd = fd
            it.events = events.toShort()
        }
        if (Os.poll(arrayOf(p), timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()) == 0) {
            throw SocketTimeoutException("peer too slow")
        }
    }

    private inline fun <T> wrap(action: () -> T): T = try {
        action()
    } catch (e: ErrnoException) {
        throw IOException(e.message, e)
    }
}
