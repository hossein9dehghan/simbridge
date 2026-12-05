package dev.simbridge.link

import dev.simbridge.link.audio.AudioBridge
import dev.simbridge.protocol.link.AudioSession
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Keeps audio off the hub's thread, which waits for the message provider: the link delivers everything on the audio
 * thread, and what is not audio goes on to [hubExecutor] in the same order. A session that has too much waiting there
 * is closed, as the link itself would do it.
 */
internal class EventSplit(
    private val hub: LinkListener,
    private val hubExecutor: Executor,
    private val audio: AudioBridge,
    private val maxWaiting: Int = 256,
) : LinkListener {
    private val waiting = HashMap<ControlSession, Int>()

    override fun onAudioOpened(session: AudioSession) = audio.onAudioOpened(session)
    override fun onAudioFrame(session: AudioSession, frame: ByteArray) = audio.onAudioFrame(session, frame)
    override fun onAudioClosed(session: AudioSession, reason: CloseReason) = audio.onAudioClosed(session, reason)

    override fun onPaired(peerStaticKey: ByteArray) = forward { hub.onPaired(peerStaticKey) }
    override fun onSessionOpened(session: ControlSession) = forward { hub.onSessionOpened(session) }
    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = forward { hub.onActiveChanged(peerStaticKey, session) }
    override fun onSessionClosed(session: ControlSession, reason: CloseReason) = forward { hub.onSessionClosed(session, reason) }
    override fun onUnpaired(peerStaticKey: ByteArray) = forward { hub.onUnpaired(peerStaticKey) }
    override fun onConnectionClosed(kind: TransportKind, reason: CloseReason) = forward { hub.onConnectionClosed(kind, reason) }
    override fun onRequest(request: LinkRequest) = counted(request.session) { hub.onRequest(request) }
    override fun onResponse(session: ControlSession, envelope: Envelope) = counted(session) { hub.onResponse(session, envelope) }

    private fun counted(session: ControlSession, action: () -> Unit) {
        val full = synchronized(waiting) {
            val now = waiting[session] ?: 0
            if (now < maxWaiting) waiting[session] = now + 1
            now >= maxWaiting
        }
        if (full) return session.close()
        forward {
            synchronized(waiting) {
                val left = (waiting[session] ?: 1) - 1
                if (left > 0) waiting[session] = left else waiting.remove(session)
            }
            if (session.isOpen) action()
        }
    }

    private fun forward(action: () -> Unit) {
        try {
            hubExecutor.execute {
                try {
                    action()
                } catch (_: Exception) {
                    // As in the link: a bug in one event ends only this event, and may quote user data.
                }
            }
        } catch (_: RejectedExecutionException) {
            // shutting down
        }
    }
}
