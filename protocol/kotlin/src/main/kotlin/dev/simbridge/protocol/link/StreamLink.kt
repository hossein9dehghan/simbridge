package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Framing
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Responder side of one stream connection (TCP socket, L2CAP channel): preface, then length-framed messages.
 * Two threads, reader and writer; both end when the stream is closed.
 */
class StreamLink private constructor(
    private val kind: TransportKind,
    private val input: InputStream,
    private val output: OutputStream,
    private val closeStream: () -> Unit,
    private val maxQueuedBytes: Int,
) : LinkTransport {
    private val outgoing = LinkedBlockingQueue<ByteArray>()
    private var queuedBytes = 0 // guarded by outgoing
    private val closed = AtomicBoolean()

    @Volatile
    private var writer: Thread? = null

    override fun send(message: ByteArray): Boolean {
        if (closed.get()) return false
        val frame = Framing.encode(message)
        synchronized(outgoing) {
            if (queuedBytes > 0 && queuedBytes + frame.size > maxQueuedBytes) return false
            queuedBytes += frame.size
            outgoing.add(frame)
        }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            closeStream()
        } catch (_: IOException) {
        }
        writer?.interrupt()
    }

    private fun start(connection: LinkConnection) {
        writer = Thread({ writeLoop(connection) }, "simbridge-${kind.name}-write").apply { isDaemon = true }
        writer?.start()
        Thread({ readLoop(connection) }, "simbridge-${kind.name}-read").apply { isDaemon = true }.start()
    }

    private fun readLoop(connection: LinkConnection) {
        try {
            val first = input.read()
            if (first >= 0) {
                connection.setChannel(Preface.channel(first.toByte()))
                while (!closed.get()) {
                    connection.onMessage(FrameReader.read(input, connection.maxMessageSize) ?: break)
                }
            }
            connection.onTransportClosed()
        } catch (e: LinkException) {
            if (e.reason == LinkException.Reason.TRUNCATED) connection.onTransportClosed() else connection.onViolation()
        } catch (_: IOException) {
            connection.onTransportClosed()
        } catch (_: RuntimeException) {
            connection.onTransportClosed()
        }
    }

    private fun writeLoop(connection: LinkConnection) {
        try {
            while (!closed.get()) {
                val frame = outgoing.take()
                output.write(frame)
                output.flush()
                synchronized(outgoing) { queuedBytes -= frame.size }
            }
        } catch (_: IOException) {
            connection.onTransportClosed()
        } catch (_: InterruptedException) {
            connection.onTransportClosed()
        }
    }

    companion object {
        /** Enough for a full-size record plus small traffic behind it. */
        const val MAX_QUEUED_BYTES = 4 * 1024 * 1024

        /**
         * Hands an accepted stream to [server]. Returns false, with the stream closed, if it was refused.
         * [closeStream] must unblock a pending read and write.
         */
        fun open(
            server: LinkServer,
            kind: TransportKind,
            input: InputStream,
            output: OutputStream,
            maxQueuedBytes: Int = MAX_QUEUED_BYTES,
            closeStream: () -> Unit,
        ): Boolean {
            require(kind != TransportKind.GATT)
            val link = StreamLink(kind, input, output, closeStream, maxQueuedBytes)
            val connection = server.connect(kind, link) ?: return false
            link.start(connection)
            return true
        }
    }
}
