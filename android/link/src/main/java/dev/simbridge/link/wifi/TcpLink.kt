package dev.simbridge.link.wifi

import dev.simbridge.link.LinkBytes
import dev.simbridge.link.PacedLink
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.StreamLink
import dev.simbridge.protocol.link.TransportKind
import java.net.Socket

/** An audio connection gets a small send buffer, because what the kernel holds cannot be dropped any more. */
object TcpLink {
    /** Linux doubles it and counts its own overhead: about 7 frames of PCM, 140 ms. */
    const val AUDIO_SEND_BUFFER = 8 * 1024

    /** Hands an accepted socket to [server]. Returns false, with it closed, if it was refused. */
    internal fun open(server: LinkServer, socket: Socket, maxQueuedBytes: Int = StreamLink.MAX_QUEUED_BYTES): Boolean = PacedLink.open(
        server, TransportKind.TCP, LinkBytes.localNetwork.count(socket.getInputStream()).buffered(), LinkBytes.localNetwork.count(socket.getOutputStream()), maxQueuedBytes,
        onAudio = { socket.sendBufferSize = AUDIO_SEND_BUFFER },
    ) { socket.close() }
}
