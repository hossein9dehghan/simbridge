package dev.simbridge.link.several

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.sms.SmsStore
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Elsewhere
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.MarkThreadRead
import dev.simbridge.protocol.v1.SmsMessage

/**
 * Tells every paired device what the user does on the others (`several.md`): a message sent from one, a conversation read on one. On the active
 * session, only if the device asked on it. No Ack, nothing is kept: what is lost is found with the history and the rows. On the hub's thread.
 */
internal class ElsewhereDesk(private val store: SmsStore) : RequestDesk {
    private val asked = HashSet<ControlSession>()
    private val active = HashMap<String, ControlSession>()

    override val kind = Envelope.PayloadCase.ELSEWHERE_REQUEST

    override fun onRequest(request: LinkRequest) {
        if (request.session.isOpen) asked += request.session
        request.ack()
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    override fun onClosed(session: ControlSession) {
        asked -= session
        active.values.remove(session)
    }

    override fun onUnpaired(peerStaticKey: ByteArray) {
        active.remove(peerTag(peerStaticKey))
    }

    /** The device [peer] sent a message, which is the row [messageId] now. */
    fun sent(peer: String, messageId: Long) {
        val others = others(peer).ifEmpty { return }
        val message = try {
            store.byId(messageId)
        } catch (_: SecurityException) {
            null
        } ?: return
        if (message.box == SmsMessage.Box.INBOX) return
        for (session in others) session.send(Envelope.newBuilder().setElsewhere(Elsewhere.newBuilder().setSent(message)))
    }

    /** The device [peer] has read a conversation that far. Whatever this phone may do with it. */
    fun read(peer: String, mark: MarkThreadRead) {
        if (mark.threadId <= 0 || (!mark.hasSms() && !mark.hasMms())) return
        for (session in others(peer)) session.send(Envelope.newBuilder().setElsewhere(Elsewhere.newBuilder().setRead(mark)))
    }

    private fun others(peer: String): List<ControlSession> = active.filter { (who, session) -> who != peer && session in asked }.values.toList()
}
