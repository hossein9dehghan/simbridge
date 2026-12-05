package dev.simbridge.link.sms

import dev.simbridge.protocol.v1.SmsMessage

/**
 * Read access to the phone's messages. Methods throw [SecurityException] without READ_SMS.
 * Never log a [SmsMessage]: its `toString` prints the text and the number.
 */
interface SmsStore {
    /** The highest inbox row id, 0 if the inbox is empty. */
    fun maxInboxId(): Long

    /** Inbox rows with an id above [id], ascending, at most [limit]. */
    fun inboxAfter(id: Long, limit: Int): List<SmsMessage>

    /** Newest first, strictly older than [beforeDateMs] (0 = no bound), in one thread (0 = all), at most [limit]. */
    fun history(threadId: Long, beforeDateMs: Long, limit: Int): List<SmsMessage>

    /** Rows of exactly one date, newest id first, at most [limit]. */
    fun historyAt(threadId: Long, dateMs: Long, limit: Int): List<SmsMessage>

    /** The row with this id, without drafts; null when there is none. */
    fun byId(id: Long): SmsMessage? = null
}

/** Sending side of SmsManager. Results come back through [OutgoingSms.onPartSent] and [OutgoingSms.onPartDelivered]. */
interface SmsSender {
    /** Null if [subscriptionId] is not an inserted SIM; [subscriptionId] 0 asks for the default SMS SIM. */
    fun resolveSubscription(subscriptionId: Int): Int?

    fun partCount(subscriptionId: Int, body: String): Int

    /** Hands the message to the modem. Throws [SecurityException] without SEND_SMS. */
    fun send(token: Long, subscriptionId: Int, address: String, body: String)
}

/** Per phone, the last inbox id that the iPhone confirmed. Must survive restarts. */
interface WatermarkStore {
    fun get(peer: String): Long?
    fun set(peer: String, id: Long)
    fun remove(peer: String)
}
