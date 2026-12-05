package dev.simbridge.link.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Build
import dev.simbridge.link.LinkBytes
import dev.simbridge.link.PacedLink
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.TransportKind
import java.io.IOException

/**
 * Accepts L2CAP channels on a dynamic PSM, for audio. Insecure by design: no bonding, our own handshake protects every byte.
 *
 * One write is one SDU, so frames that wait together travel in one, at most as long as the iPhone accepts. On Android,
 * flush waits until the Bluetooth stack has taken the bytes from the socket: that is what [PacedLink] sees as waiting.
 */
internal class L2capServer private constructor(private val server: LinkServer, private val socket: BluetoothServerSocket, val psm: Int) : AutoCloseable {

    @Volatile
    private var closed = false

    private val thread = Thread(::acceptLoop, "simbridge-l2cap-accept").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        var failures = 0
        while (!closed) {
            val peer = try {
                socket.accept()
            } catch (_: IOException) {
                // Usually Bluetooth was turned off; a new server is made when it is back.
                if (closed || ++failures >= MAX_FAILURES || !pause()) return
                continue
            }
            failures = 0
            try {
                PacedLink.open(
                    server, TransportKind.L2CAP, LinkBytes.bluetooth.count(peer.inputStream).buffered(), LinkBytes.bluetooth.count(peer.outputStream), maxWrite = peer.maxTransmitPacketSize,
                ) { peer.close() }
            } catch (_: IOException) {
                closeQuietly(peer)
            } catch (_: RuntimeException) {
                closeQuietly(peer)
            }
        }
    }

    private fun pause(): Boolean = try {
        Thread.sleep(PAUSE_MS)
        true
    } catch (_: InterruptedException) {
        false
    }

    private fun closeQuietly(peer: BluetoothSocket) {
        try {
            peer.close()
        } catch (_: IOException) {
        }
    }

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (_: IOException) {
        }
        thread.interrupt()
    }

    companion object {
        private const val MAX_FAILURES = 5
        private const val PAUSE_MS = 200L

        /**
         * Null if the phone cannot open an L2CAP server, as always before Android 10 (API 29): then INFO says PSM 0 and only GATT is
         * there. Needs BLUETOOTH_CONNECT.
         */
        @SuppressLint("MissingPermission") // checked by BleTransport before anything is started
        fun open(adapter: BluetoothAdapter, server: LinkServer): L2capServer? = if (Build.VERSION.SDK_INT < 29) null else try {
            adapter.listenUsingInsecureL2capChannel().let { L2capServer(server, it, it.psm) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}
