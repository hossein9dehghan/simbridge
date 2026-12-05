package dev.simbridge.link.wifi

import dev.simbridge.protocol.link.LinkServer
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket

/**
 * Accepts TCP connections on an ephemeral port and hands local ones to the [LinkServer]. [configure] sets the socket
 * options that only Android has ([UserTimeout]).
 */
internal class TcpServer(
    private val server: LinkServer,
    private val policy: LocalPeerPolicy,
    private val configure: (Socket) -> Unit = {},
) : AutoCloseable {
    private val socket = ServerSocket(0, BACKLOG)
    val port: Int get() = socket.localPort

    private val thread = Thread(::acceptLoop, "simbridge-tcp-accept").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        while (!socket.isClosed) {
            val peer = try {
                socket.accept()
            } catch (_: IOException) {
                if (socket.isClosed) return
                pause() // e.g. out of file descriptors
                continue
            }
            try {
                admit(peer)
            } catch (_: IOException) {
                closeQuietly(peer)
            } catch (_: RuntimeException) {
                closeQuietly(peer)
            }
        }
    }

    private fun admit(peer: Socket) {
        if (!policy.allows(peer.localAddress, peer.inetAddress)) return closeQuietly(peer)
        peer.tcpNoDelay = true
        configure(peer)
        TcpLink.open(server, peer)
    }

    private fun pause() {
        try {
            Thread.sleep(200)
        } catch (_: InterruptedException) {
        }
    }

    private fun closeQuietly(peer: Socket) {
        try {
            peer.close()
        } catch (_: IOException) {
        }
    }

    override fun close() {
        socket.close()
        thread.interrupt()
    }

    private companion object {
        const val BACKLOG = 8
    }
}
