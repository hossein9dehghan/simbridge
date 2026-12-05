package dev.simbridge.link

import dev.simbridge.link.audio.Backlog
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.link.FrameReader
import dev.simbridge.protocol.link.LinkConnection
import dev.simbridge.protocol.link.LinkException
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTransport
import dev.simbridge.protocol.link.Preface
import dev.simbridge.protocol.link.StreamLink
import dev.simbridge.protocol.link.TransportKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** [StreamLink] for a TCP socket or an L2CAP channel, which can also say how much is waiting to be sent. */
internal class PacedLink private constructor(
    private val kind: TransportKind,
    private val input: InputStream,
    private val output: OutputStream,
    private val maxQueuedBytes: Int,
    private val maxWrite: Int,
    private val onAudio: () -> Unit,
    private val closeStream: () -> Unit,
) : LinkTransport, Backlog {
    private val outgoing = LinkedBlockingQueue<ByteArray>()
    private var queuedBytes = 0 // guarded by outgoing
    private var queuedMessages = 0 // guarded by outgoing
    private val closed = AtomicBoolean()

    @Volatile
    private var writer: Thread? = null

    override val waiting: Int get() = synchronized(outgoing) { queuedMessages }
    @Volatile
    private var slowestNs = 0L
    override fun slowestWriteMs() = (slowestNs / 1_000_000).also { slowestNs = 0 }
    override val limit: Int get() = if (kind == TransportKind.L2CAP) L2CAP_WAITING else super.limit

    override fun send(message: ByteArray): Boolean {
        Backlog.tell(this)
        if (closed.get()) return false
        val frame = Framing.encode(message)
        synchronized(outgoing) {
            if (queuedBytes > 0 && queuedBytes + frame.size > maxQueuedBytes) return false
            queuedBytes += frame.size
            queuedMessages++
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
                if (first.toByte() == Preface.AUDIO) {
                    hurry()
                    onAudio()
                }
                while (!closed.get()) connection.onMessage(FrameReader.read(input, connection.maxMessageSize) ?: break)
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

    /** Sound must not wait behind what else this phone does. */
    private fun hurry() {
        Thread.currentThread().priority = Thread.MAX_PRIORITY
        writer?.priority = Thread.MAX_PRIORITY
    }

    private fun writeLoop(connection: LinkConnection) {
        try {
            while (!closed.get()) {
                var bytes = outgoing.take()
                var messages = 1
                if (bytes.size < maxWrite) {
                    val joined = ByteArrayOutputStream().apply { write(bytes) }
                    while (true) {
                        val next = outgoing.peek() ?: break
                        if (joined.size() + next.size > maxWrite) break
                        joined.write(outgoing.remove())
                        messages++
                    }
                    if (messages > 1) bytes = joined.toByteArray()
                }
                val begun = System.nanoTime()
                output.write(bytes)
                output.flush()
                slowestNs = maxOf(slowestNs, System.nanoTime() - begun)
                synchronized(outgoing) {
                    queuedBytes -= bytes.size
                    queuedMessages -= messages
                }
            }
        } catch (_: IOException) {
            connection.onTransportClosed()
        } catch (_: InterruptedException) {
            connection.onTransportClosed()
        }
    }

    companion object {
        /**
         * Bluetooth sends at its connection events (iPhones: 15 to 30 ms or more), and the test phone's sound comes in pieces of
         * 60 ms. With 2 a part of it would be dropped although the radio has room (BleCallTest).
         */
        const val L2CAP_WAITING = 4

        /** On L2CAP, which carries audio only. More than the handshake or a second of sound. */
        const val L2CAP_QUEUED_BYTES = 16 * 1024

        /**
         * Hands an accepted stream to [server]. Returns false, with it closed, if it was refused. [closeStream] must
         * unblock a pending read and write. Messages that wait together are written together up to [maxWrite] bytes.
         * [onAudio]: it turned out to be an audio connection.
         */
        fun open(
            server: LinkServer,
            kind: TransportKind,
            input: InputStream,
            output: OutputStream,
            maxQueuedBytes: Int = if (kind == TransportKind.L2CAP) L2CAP_QUEUED_BYTES else StreamLink.MAX_QUEUED_BYTES,
            maxWrite: Int = 0,
            onAudio: () -> Unit = {},
            closeStream: () -> Unit,
        ): Boolean {
            require(kind != TransportKind.GATT)
            val link = PacedLink(kind, input, output, maxQueuedBytes, maxWrite, onAudio, closeStream)
            val connection = server.connect(kind, link) ?: return false
            link.start(connection)
            return true
        }
    }
}
