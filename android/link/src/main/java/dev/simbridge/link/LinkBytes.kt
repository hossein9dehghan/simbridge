package dev.simbridge.link

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Bytes between this phone and paired iPhones since this process started, as they go into Android's sockets and its Bluetooth: sealed records
 * with their framing, without what TCP, IP and the radio add. Everything that SimBridge exchanges with an iPhone passes here.
 */
object LinkBytes {
    class Count internal constructor() {
        private val incoming = AtomicLong()
        private val outgoing = AtomicLong()
        val received: Long get() = incoming.get()
        val sent: Long get() = outgoing.get()
        val total: Long get() = received + sent

        fun onReceived(bytes: Int) {
            if (bytes > 0) incoming.addAndGet(bytes.toLong())
        }

        fun onSent(bytes: Int) {
            outgoing.addAndGet(bytes.toLong())
        }

        fun count(input: InputStream): InputStream = object : FilterInputStream(input) {
            override fun read(): Int = super.read().also { if (it >= 0) onReceived(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::onReceived)
        }

        fun count(output: OutputStream): OutputStream = object : FilterOutputStream(output) {
            override fun write(b: Int) {
                out.write(b)
                onSent(1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                onSent(len)
            }
        }
    }

    /** GATT and L2CAP. */
    val bluetooth = Count()

    /** TCP, which only hosts of the same subnet may open ([dev.simbridge.link.wifi.LocalPeerPolicy]). */
    val localNetwork = Count()
}
