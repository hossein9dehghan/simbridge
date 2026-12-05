package dev.simbridge.link.call

import dev.simbridge.link.ask.RateLimit
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.Error as ProtoError

/** RejectCall, also with a text for the caller (`calls.md`). On the hub's thread. */
internal class RejectText(
    private val calls: CallCenter,
    private val outgoing: OutgoingSms,
    private val isEmergency: (String) -> Boolean,
    private val clock: LinkClock,
) {
    private val daily = RateLimit(clock, A_DAY, DAY_MS)

    /** When a caller last got one; numbers in memory only. */
    private val told = HashMap<String, Long>()

    fun onReject(request: LinkRequest) {
        val reject = request.envelope.rejectCall
        val id = reject.clientMessageId
        val text = reject.message
        if (id.isEmpty() && text.isEmpty()) return calls.reject(request)
        if (!OutgoingSms.ID.matches(id) || text.isEmpty() || text.length > OutgoingSms.MAX_BODY) return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "message") }
        val peer = peerTag(request.session.peerStaticKey)
        calls.reject(request) { caller ->
            if (outgoing.knows(peer, id)) return@reject
            val number = PhoneNumbers.normalize(caller.address)
            if (number == null || !mayText(caller, number) || !daily.take(peer)) {
                outgoing.refuse(peer, id, NOT_SENT)
                return@reject
            }
            told[number] = clock.nowMs()
            val sms = SendSms.newBuilder().setClientMessageId(id).setAddress(number).setBody(text).setSubscriptionId(caller.subscription).build()
            if (outgoing.send(peer, sms).error != null) outgoing.refuse(peer, id, NOT_SENT)
        }
    }

    private fun mayText(caller: CallCenter.Rejected, number: String): Boolean {
        val now = clock.nowMs()
        told.values.removeAll { now - it >= AGAIN_MS }
        return !caller.emergency && number.count { it in '0'..'9' } >= 7 && !isEmergency(number) && number !in told
    }

    companion object {
        /** SmsStatus.error_code: the text was not sent, by our own rules. */
        const val NOT_SENT = -1
        const val AGAIN_MS = 600_000L
        const val A_DAY = 30
        const val DAY_MS = 24 * 3_600_000L
    }
}
