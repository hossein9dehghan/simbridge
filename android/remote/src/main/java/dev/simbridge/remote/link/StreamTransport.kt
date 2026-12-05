package dev.simbridge.remote.link

import dev.simbridge.protocol.link.TransportKind
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A TCP connection or an L2CAP channel. Two threads, which block; everything else is on the loop. One write to an L2CAP channel is one packet of at most
 * [maxWrite] bytes.
 */
class StreamTransport(
    private val loop: Loop,
    override val kind: TransportKind,
    override val candidate: String,
    override val connectedAtMs: Long,
    private val input: InputStream,
    private val output: OutputStream,
    private val maxWrite: Int = Int.MAX_VALUE,
    private val closeStream: () -> Unit,
    private val unacknowledged: () -> Int = { 0 },
    private val open: ((RemoteTransport?) -> Unit) -> Unit = { it(null) },
) : RemoteTransport {
    private class Outgoing(val bytes: ByteArray, val done: (Boolean) -> Unit)

    private val outgoing = LinkedBlockingQueue<Outgoing>()
    private val closed = AtomicBoolean()
    private var writer: Thread? = null

    override val framing: LinkFraming = if (kind == TransportKind.L2CAP) LinkFraming.L2cap else LinkFraming.Tcp
    override val unacknowledgedBytes: Int get() = unacknowledged()

    override fun start(events: RemoteTransport.Events) {
        Thread({ readLoop(events) }, "simbridge-remote-$kind-read").apply { isDaemon = true }.start()
        writer = Thread({ writeLoop() }, "simbridge-remote-$kind-write").apply { isDaemon = true }.also { it.start() }
    }

    private fun readLoop(events: RemoteTransport.Events) {
        val buffer = ByteArray(64 * 1024)
        try {
            while (!closed.get()) {
                val n = input.read(buffer)
                if (n < 0) break
                val chunk = buffer.copyOf(n)
                loop.post { if (!closed.get()) events.onChunk(chunk) }
            }
        } catch (_: IOException) {
        } catch (_: RuntimeException) {
            // whatever the Bluetooth socket throws
        }
        loop.post { if (!closed.get()) events.onClosed() }
    }

    private fun writeLoop() {
        while (!closed.get()) {
            val next = try {
                outgoing.take()
            } catch (_: InterruptedException) {
                return
            }
            val ok = try {
                var at = 0
                while (at < next.bytes.size) {
                    val n = minOf(maxWrite, next.bytes.size - at)
                    output.write(next.bytes, at, n)
                    at += n
                }
                output.flush()
                true
            } catch (_: IOException) {
                false
            } catch (_: RuntimeException) {
                false
            }
            loop.post { next.done(ok) }
        }
    }

    override fun write(chunk: ByteArray, done: (Boolean) -> Unit) {
        if (closed.get()) loop.post { done(false) } else outgoing += Outgoing(chunk, done)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Closing a socket may block for a moment on some phones.
        Thread({
            try {
                closeStream()
            } catch (_: IOException) {
            } catch (_: RuntimeException) {
            }
            writer?.interrupt()
        }, "simbridge-remote-$kind-close").apply { isDaemon = true }.start()
    }

    override fun openAudio(done: (RemoteTransport?) -> Unit) = open(done)
}
