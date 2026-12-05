package dev.simbridge.link.mms

import dev.simbridge.link.call.PhoneNumbers
import dev.simbridge.protocol.v1.MmsMessage
import dev.simbridge.protocol.v1.MmsPart
import dev.simbridge.protocol.v1.SmsMessage

/** The messaging app's MMS. Methods throw SecurityException without READ_SMS. Never log a message. */
internal interface MmsStore {
    /** The highest id of a received and fetched message, 0: none. */
    fun maxId(): Long

    /** Received and fetched, with an id above [id], ascending. */
    fun after(id: Long, limit: Int): List<MmsMessage>

    /** Newest first; [beforeMs] 0: no bound. Also what was sent, and notices of what was not fetched. */
    fun rows(sinceMs: Long, beforeMs: Long, limit: Int): List<MmsMessage>

    fun rowsAt(dateMs: Long, limit: Int): List<MmsMessage>
}

/** What a row of Android's becomes. No Android types. */
internal object MmsRows {
    class Address(val number: String, val type: Int)
    class Part(val id: Long, val contentType: String, val name: String, val text: String?, val size: Long)

    const val FROM = 137
    const val TO = 151
    const val CC = 130

    /** Android's placeholder for "this phone". */
    private const val SELF = "insert-address-token"
    const val MAX_TEXT = 4_000
    const val MAX_SUBJECT = 200
    const val MAX_PARTS = 30
    private const val MAX_NAME = 120
    private val PICTURES = setOf("image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif", "image/bmp")

    /** A message: its notification or its content (RFC-less numbers of Android's PDU table). */
    const val NOTIFICATION = 130
    const val RETRIEVED = 132

    fun box(box: Int): SmsMessage.Box = when (box) {
        1 -> SmsMessage.Box.INBOX
        2 -> SmsMessage.Box.SENT
        4 -> SmsMessage.Box.OUTBOX
        5 -> SmsMessage.Box.FAILED
        else -> SmsMessage.Box.BOX_UNSPECIFIED
    }

    fun message(
        id: Long, threadId: Long, dateS: Long, box: Int, read: Boolean, subscription: Int, subject: String, downloaded: Boolean,
        addresses: List<Address>, parts: List<Part>,
        /** Of the SIMs; those that Android tells. */
        own: List<String>,
    ): MmsMessage {
        val sent = box != 1
        fun mine(number: String) = number == SELF || own.any { it.isNotEmpty() && PhoneNumbers.same(it, number) }
        val from = addresses.firstOrNull { it.type == FROM }?.number?.takeIf { it != SELF }.orEmpty()
        val everybody = addresses.filter { it.type == TO || it.type == CC }.map { it.number }.filter { it.isNotBlank() }.distinct()
        val others = everybody.filterNot(::mine)
        // Of an own number that Android does not tell, one recipient of what was received is this phone.
        val to = if (!sent && others.size == 1 && everybody.size == 1) emptyList() else others
        val unknownSelf = !sent && own.all { it.isEmpty() } && everybody.none(::mine)
        val people = if (sent) to.size else 1 + to.size - (if (unknownSelf && to.isNotEmpty()) 1 else 0)
        val text = parts.filter { it.contentType == "text/plain" }.mapNotNull { it.text }.filter { it.isNotEmpty() }.joinToString("\n")
        val cut = text.length > MAX_TEXT
        val b = MmsMessage.newBuilder().setId(id).setThreadId(threadId).setDateMs(maxOf(0, dateS) * 1_000).setBox(box(box)).setRead(read)
            .setSubscriptionId(maxOf(0, subscription)).setFrom(if (sent) "" else from).addAllTo(to.take(50)).setGroup(people > 1)
            .setSubject(subject.take(MAX_SUBJECT)).setNotDownloaded(!downloaded)
        if (!downloaded) return b.build()
        return b.setText(if (cut) text.take(MAX_TEXT) else text).setTextCut(cut).addAllParts(
            parts.filter { it.contentType != "application/smil" && (cut || it.contentType != "text/plain") }.take(MAX_PARTS).map(::part),
        ).build()
    }

    private fun part(p: Part): MmsPart = MmsPart.newBuilder().setId(p.id).setContentType(p.contentType.take(100)).setSize(maxOf(0, p.size)).setName(p.name.take(MAX_NAME))
        .setThumbnail(p.contentType.lowercase() in PICTURES).build()

    /** Nothing of it is there yet: the messaging app writes it in several steps. */
    fun incomplete(message: MmsMessage) = !message.notDownloaded && message.partsCount == 0 && message.text.isEmpty()

    /** Alone larger than a page. */
    fun smaller(message: MmsMessage): MmsMessage {
        val text = message.toBuilder().clearText().setTextCut(true)
        val parts = text.partsList.take(10)
        return text.clearParts().addAllParts(parts).build()
    }

    /** Android keeps the subject as the bytes of its charset, each in one character. */
    fun subject(stored: String, charset: Int): String =
        if (charset == 106 && stored.all { it.code < 256 }) String(stored.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8) else stored
}
