package dev.simbridge.link.harness

import dev.simbridge.link.PacedLink
import dev.simbridge.protocol.link.GattLink
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.TransportKind
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Bluetooth without a radio, for tests on this Mac only: the real [GattLink] and [PacedLink], with loopback sockets in
 * the place of GATT and L2CAP, the latter as slow as [air] says. Only the Android callbacks of `ble/` are missing.
 *
 * A GATT connection is a socket with `op (1) || length (4) || value` in both directions:
 * `M` MTU (2 bytes), `N` notifications (1 byte), `W` a write to RX, answered by `w` (1 byte, 1 = accepted); `n` a notification.
 */
internal class RadioBridge(private val server: LinkServer, private val air: Air = Air()) : AutoCloseable {
    private val open = ConcurrentHashMap.newKeySet<Socket>()

    /** Out of reach: what is open breaks, and nothing connects. */
    @Volatile
    var away = false
        set(value) {
            field = value
            if (value) open.forEach(Socket::close)
        }

    private val gatt = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val l2cap = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))

    val gattPort: Int get() = gatt.localPort

    /** Stands for the PSM: it has 16 bits too. */
    val l2capPort: Int get() = l2cap.localPort

    init {
        accept("gatt", gatt, ::serveGatt)
        accept("l2cap", l2cap) { s ->
            s.tcpNoDelay = true
            PacedLink.open(
                server, TransportKind.L2CAP, air.input(s.getInputStream()).buffered(), air.output(s.getOutputStream()), maxWrite = L2CAP_MTU,
            ) {
                open -= s
                s.close()
            }
        }
    }

    private fun accept(name: String, socket: ServerSocket, serve: (Socket) -> Unit) = thread("accept-$name") {
        while (true) {
            val s = socket.accept()
            if (away) {
                s.close()
                continue
            }
            open += s
            if (away) s.close()
            serve(s)
        }
    }

    private fun thread(name: String, body: () -> Unit) {
        Thread(
            {
                try {
                    body()
                } catch (_: IOException) {
                    // closed
                }
            },
            "harness-$name",
        ).apply { isDaemon = true }.start()
    }

    private fun serveGatt(socket: Socket) {
        socket.tcpNoDelay = true
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = DataOutputStream(socket.getOutputStream().buffered())
        val sender = Executors.newSingleThreadExecutor { Thread(it, "harness-gatt-send").apply { isDaemon = true } }

        fun send(op: Char, value: ByteArray) {
            output.writeByte(op.code)
            output.writeInt(value.size)
            output.write(value)
            output.flush()
        }

        lateinit var link: GattLink
        val notify = { value: ByteArray ->
            try {
                sender.execute {
                    val ok = try {
                        send('n', value)
                        true
                    } catch (_: IOException) {
                        false
                    }
                    link.onNotificationSent(ok)
                }
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }
        link = GattLink.open(server, notify) { socket.close() } ?: return sender.shutdown()
        thread("gatt") {
            try {
                while (true) {
                    val op = input.readByte().toInt().toChar()
                    val value = ByteArray(input.readInt().also { if (it !in 0..512) throw IOException("too long") }).also(input::readFully)
                    when (op) {
                        'M' -> link.onMtu(((value[0].toInt() and 0xff) shl 8) or (value[1].toInt() and 0xff))
                        'N' -> link.onNotificationsEnabled(value[0].toInt() == 1)
                        'W' -> {
                            val accepted = byteArrayOf(if (link.onWrite(value)) 1 else 0)
                            sender.execute {
                                try {
                                    send('w', accepted)
                                } catch (_: IOException) {
                                    // The reader notices.
                                }
                            }
                        }
                    }
                }
            } finally {
                open -= socket
                link.onDisconnected()
                socket.close()
                sender.shutdown()
            }
        }
    }

    override fun close() {
        gatt.close()
        l2cap.close()
    }

    companion object {
        /** What iPhones are said to accept in one SDU; not measured. */
        const val L2CAP_MTU = 1_024
    }
}
