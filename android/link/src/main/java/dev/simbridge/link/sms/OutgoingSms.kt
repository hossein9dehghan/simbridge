package dev.simbridge.link.sms

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.SmsStatus
import java.io.File
import java.util.IdentityHashMap
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * Handles SendSms: validates, sends each `client_message_id` at most once, and reports SmsStatus until the iPhone
 * confirms it.
 *
 * The iPhone repeats SendSms when a connection ends before our Ack, so ids are remembered on disk, before the message
 * is handed to the modem: after a crash a message may stay unsent, but it is never sent twice. Only ids and states are
 * stored, never numbers or text.
 *
 * Not thread-safe: use from one thread.
 */
internal class OutgoingSms(
    private val sender: SmsSender,
    file: File,
    private val maxEntries: Int = 500,
    /** States went out again whose first report was not confirmed. */
    private val onResend: () -> Unit = {},
) {
    /** A message of the iPhone [peer] became the row [messageId] of Android's store: sent, or failed after it was stored. Once for each message. */
    var onStored: (peer: String, messageId: Long) -> Unit = { _, _ -> }

    private class Entry(
        val token: Long,
        val peer: String,
        val clientId: String,
        val parts: Int,
        val sent: MutableSet<Int> = HashSet(),
        val delivered: MutableSet<Int> = HashSet(),
        var state: SmsStatus.State = SmsStatus.State.QUEUED,
        var errorCode: Int = 0,
        var messageId: Long = 0,
        var reported: Boolean = false,
    ) {
        /** Its session ended before the report was confirmed. */
        var lost = false
    }

    private val file = AtomicTextFile(file)
    private val entries = LinkedHashMap<Long, Entry>()
    private val active = HashMap<String, ControlSession>()
    private val inFlight = IdentityHashMap<ControlSession, MutableMap<Long, Pair<Entry, SmsStatus.State>>>()
    private var nextToken = 1L

    init {
        try {
            this.file.read()?.let(::restore)
        } catch (_: java.io.IOException) {
        }
    }

    /** What became of a wish to send. */
    class Outcome(val error: ProtoError.Code? = null, val detail: String = "")

    fun handle(request: LinkRequest) {
        val sms = request.envelope.sendSms
        answer(request, send(peerTag(request.session.peerStaticKey), sms, request::ack))
    }

    /** True: there was something wrong, and it is answered. */
    fun answer(request: LinkRequest, outcome: Outcome): Boolean = outcome.error?.let { request.error(it, outcome.detail) } != null

    fun knows(peer: String, clientId: String) = entries.values.any { it.peer == peer && it.clientId == clientId }

    /** Whether [sms] could be sent now. */
    fun check(sms: SendSms): Outcome {
        if (!ID.matches(sms.clientMessageId)) return invalid("client_message_id")
        if (!validAddress(sms.address)) return invalid("address")
        if (sms.body.isEmpty() || sms.body.length > MAX_BODY) return invalid("body")
        if (sms.subscriptionId < 0) return invalid("subscription_id")
        val subscription = try {
            sender.resolveSubscription(sms.subscriptionId)
        } catch (_: SecurityException) {
            return Outcome(ProtoError.Code.PERMISSION_DENIED)
        } ?: return Outcome(ProtoError.Code.NOT_FOUND, "subscription_id")
        return if (sender.partCount(subscription, sms.body) in 1..MAX_PARTS) Outcome() else invalid("body")
    }

    private fun invalid(field: String) = Outcome(ProtoError.Code.INVALID_ARGUMENT, field)

    /** Sends an id once, for the iPhone [peer]; [accepted] runs before its state is reported. */
    fun send(peer: String, sms: SendSms, accepted: () -> Unit = {}): Outcome {
        if (!ID.matches(sms.clientMessageId)) return invalid("client_message_id")
        entries.values.firstOrNull { it.peer == peer && it.clientId == sms.clientMessageId }?.let { known ->
            accepted()
            report(known)
            return Outcome()
        }
        check(sms).let { if (it.error != null) return it }
        val subscription = checkNotNull(sender.resolveSubscription(sms.subscriptionId))
        val parts = sender.partCount(subscription, sms.body)

        val entry = Entry(nextToken++, peer, sms.clientMessageId, parts)
        entries[entry.token] = entry
        trim()
        try {
            save()
        } catch (e: java.io.IOException) {
            entries.remove(entry.token) // not remembered, so not sent: the iPhone may safely try again
            throw e
        }
        try {
            sender.send(entry.token, subscription, sms.address, sms.body)
        } catch (_: SecurityException) {
            forget(entry)
            return Outcome(ProtoError.Code.PERMISSION_DENIED)
        } catch (_: RuntimeException) {
            // Unclear whether it left: keep the id, so that a repeated request cannot send it twice.
            entry.errorCode = ERROR_GENERIC
            entry.state = SmsStatus.State.FAILED
            saveQuietly()
        }
        accepted()
        report(entry)
        return Outcome()
    }

    /** A message that will not be sent: the iPhone is told under its id, which is used up. */
    fun refuse(peer: String, clientId: String, errorCode: Int) {
        if (!ID.matches(clientId) || knows(peer, clientId)) return
        val entry = Entry(nextToken++, peer, clientId, 1, state = SmsStatus.State.FAILED, errorCode = errorCode)
        entries[entry.token] = entry
        trim()
        saveQuietly()
        report(entry)
    }

    /** The modem finished with one part. [errorCode] 0 means sent. */
    fun onPartSent(token: Long, part: Int, errorCode: Int, messageId: Long?) {
        val e = entries[token] ?: return
        if (part !in 0 until e.parts) return
        if (messageId != null && messageId > 0 && e.messageId == 0L) e.messageId = messageId
        if (errorCode != 0) {
            move(e, SmsStatus.State.FAILED, errorCode)
        } else if (e.sent.add(part) && e.sent.size == e.parts) {
            move(e, SmsStatus.State.SENT)
        }
        saveQuietly()
    }

    /** A delivery report for one part. Failed or pending reports leave the message at SENT. */
    fun onPartDelivered(token: Long, part: Int, delivered: Boolean) {
        val e = entries[token] ?: return
        if (!delivered || part !in 0 until e.parts) return
        if (e.delivered.add(part) && e.delivered.size == e.parts) move(e, SmsStatus.State.DELIVERED)
        saveQuietly()
    }

    /** Status reports go to [session] from now on; null while the phone is not connected. */
    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
        flush(peer)
    }

    /** What [session] left unconfirmed is sent again on the active session. */
    fun onClosed(session: ControlSession) {
        val peer = peerTag(session.peerStaticKey)
        inFlight.remove(session)?.values?.forEach { (entry, state) -> if (entry.state == state) entry.lost = true }
        if (active[peer] === session) active.remove(peer)
        flush(peer)
    }

    /** Sends every unconfirmed state that is not already on its way on some open session. */
    private fun flush(peer: String) {
        val session = active[peer] ?: return
        val underway = inFlight.values.flatMap { it.values }
        val due = entries.values.filter { e -> e.peer == peer && !e.reported && underway.none { (entry, state) -> entry === e && state == e.state } }
        due.forEach { push(session, it) }
        if (due.any { it.lost }) onResend()
        due.forEach { it.lost = false }
    }

    fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        active.remove(peer)
        if (entries.values.removeAll { it.peer == peer }) saveQuietly()
    }

    /** An Ack or Error for one of our status reports. False if it belongs to something else. */
    fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        val (entry, state) = inFlight[session]?.remove(envelope.inReplyTo) ?: return false
        if (entry.state == state && !entry.reported) {
            entry.reported = true
            saveQuietly()
        }
        return true
    }

    private fun move(e: Entry, to: SmsStatus.State, errorCode: Int = 0) {
        val allowed = when (e.state) {
            SmsStatus.State.QUEUED -> true
            SmsStatus.State.SENT -> to == SmsStatus.State.DELIVERED
            else -> false
        }
        if (!allowed) return
        e.state = to
        e.errorCode = errorCode
        e.reported = false
        report(e)
        if (e.messageId > 0 && (to == SmsStatus.State.SENT || to == SmsStatus.State.FAILED)) onStored(e.peer, e.messageId)
    }

    private fun report(e: Entry) {
        active[e.peer]?.let { push(it, e) }
    }

    private fun push(session: ControlSession, e: Entry) {
        val status = SmsStatus.newBuilder().setClientMessageId(e.clientId).setMessageId(e.messageId).setState(e.state).setErrorCode(e.errorCode)
        val id = session.send(Envelope.newBuilder().setSmsStatus(status)) ?: return
        inFlight.getOrPut(session) { HashMap() }[id] = e to e.state
    }

    private fun forget(e: Entry) {
        entries.remove(e.token)
        saveQuietly()
    }

    private fun trim() {
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
    }

    private fun saveQuietly() {
        try {
            save()
        } catch (_: java.io.IOException) {
            // The state is repeated from memory; only a restart could repeat or lose one status report.
        }
    }

    private fun save() {
        val lines = entries.values.map { e ->
            listOf(
                e.token, e.peer, e.clientId, e.parts, indices(e.sent), indices(e.delivered), e.state.number, e.errorCode, e.messageId,
                if (e.reported) 1 else 0,
            ).joinToString("\t")
        }
        file.write(listOf(HEADER, nextToken.toString()) + lines)
    }

    private fun indices(parts: Set<Int>) = if (parts.isEmpty()) "-" else parts.sorted().joinToString(",")

    private fun restore(lines: List<String>) {
        if (lines.size < 2 || lines[0] != HEADER) return
        for (line in lines.drop(2)) {
            val f = line.split('\t')
            if (f.size != 10) continue
            try {
                val e = Entry(
                    f[0].toLong(), f[1], f[2], f[3].toInt(), parse(f[4]), parse(f[5]),
                    SmsStatus.State.forNumber(f[6].toInt()) ?: continue, f[7].toInt(), f[8].toLong(), f[9] == "1",
                )
                entries[e.token] = e
            } catch (_: NumberFormatException) {
            }
        }
        // Tokens name PendingIntents of earlier runs: never reuse one.
        nextToken = maxOf(lines[1].toLongOrNull() ?: 1L, (entries.keys.maxOrNull() ?: 0L) + 1)
    }

    private fun parse(text: String): MutableSet<Int> =
        if (text == "-") HashSet() else text.split(',').mapTo(HashSet()) { it.toInt() }

    companion object {
        private const val HEADER = "simbridge-outgoing-1"
        val ID = Regex("[A-Za-z0-9-]{1,64}")
        private val ADDRESS = Regex("\\+?[0-9*#(). -]{1,40}")

        /** SmsManager.RESULT_ERROR_GENERIC_FAILURE. */
        const val ERROR_GENERIC = 1

        /** About ten concatenated UCS-2 messages. */
        const val MAX_BODY = 1600
        const val MAX_PARTS = 25

        fun validAddress(address: String): Boolean = ADDRESS.matches(address) && address.any { it in '0'..'9' }
    }
}
