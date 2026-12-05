package dev.simbridge.link.sleep

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.Fragmenter
import dev.simbridge.protocol.link.Reassembler
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.Envelope

/** A suspended iPhone: it runs only when a notification arrives, and then answers. One object per GATT connection. */
class SimIphone(
    key: SoftwareKeyAgreement,
    responderKey: ByteArray,
    private val limit: Int = 182,
    /** One write with response to RX; the answer comes to [onWritten]. */
    private val write: (ByteArray) -> Unit,
) {
    private val initiator = Initiator(key, responderKey, HandshakeMode.RESUME, null)
    private val fragmenter = Fragmenter()
    private val reassembler = Reassembler { 1 shl 20 }
    private val writes = ArrayDeque<ByteArray>()
    private var writing = false
    private var flights = 0
    private var session: Session? = null
    private var ids = 1L

    /** A reset, garbage or a write error: it gives up this connection, as the spec wants. */
    var gaveUp = false
        private set
    var onGiveUp: () -> Unit = {}
    var acks = true
    val open get() = session != null && !gaveUp
    val received = ArrayList<Envelope>()
    val sms get() = received.filter { it.hasSmsReceived() }.map { it.smsReceived.message.id }

    fun hello() = queue(initiator.clientHello())

    fun send(build: Envelope.Builder.() -> Unit): Long {
        val id = ids++
        val e = Envelope.newBuilder().setRequestId(id).apply(build).build()
        queue(checkNotNull(session).sealer(Channel.CONTROL).seal(e.toByteArray()))
        return id
    }

    private fun queue(message: ByteArray) {
        writes += fragmenter.split(message, limit)
        pump()
    }

    private fun pump() {
        if (writing || gaveUp) return
        val next = writes.removeFirstOrNull() ?: return
        writing = true
        write(next)
    }

    fun onWritten(ok: Boolean) {
        writing = false
        if (ok) pump() else giveUp()
    }

    fun onNotification(value: ByteArray) {
        if (gaveUp) return
        val message = try {
            reassembler.add(value)
        } catch (_: Exception) {
            return giveUp() // also the reset
        } ?: return
        val s = session
        if (s != null) return record(Envelope.parseFrom(s.opener(Channel.CONTROL).open(message)))
        flights++
        if (flights == 1) return initiator.readServerHello(message)
        val fin = initiator.readServerFinished(message)
        session = fin.session
        queue(fin.clientFinished)
    }

    private fun record(e: Envelope) {
        received += e
        val wanted = e.inReplyTo == 0L && (e.hasSmsReceived() || e.hasSmsStatus() || e.hasCallLogPage())
        if (acks && wanted) send { inReplyTo = e.requestId; ack = Ack.getDefaultInstance() }
        if (e.hasPing()) send { inReplyTo = e.requestId; pong = dev.simbridge.protocol.v1.Pong.getDefaultInstance() }
    }

    private fun giveUp() {
        if (gaveUp) return
        gaveUp = true
        onGiveUp()
    }
}
