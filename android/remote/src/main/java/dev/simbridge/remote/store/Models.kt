package dev.simbridge.remote.store

import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.MmsMessage
import dev.simbridge.protocol.v1.MmsPart
import dev.simbridge.protocol.v1.SmsMessage

/** The order matters: a status only moves forward. */
enum class MessageStatus { SENDING, SENT, DELIVERED, FAILED }

/** A place in a conversation. */
data class Cursor(val dateMs: Long, val order: Long)

data class Message(
    val id: Long,
    val thread: Long,
    val dateMs: Long,
    /** Second sort key after the date. */
    val order: Long,
    val text: String,
    val outgoing: Boolean,
    val status: MessageStatus,
    /** It failed here without an answer: it may have been sent. */
    val unconfirmed: Boolean,
    val subscription: Int,
    val unread: Boolean,
    val mms: MmsContent? = null,
) {
    val cursor get() = Cursor(dateMs, order)
}

/** A conversation as the list shows it. [address] is empty for a group, which has [members]. */
data class Conversation(
    val id: Long,
    val address: String,
    val phoneThread: Long,
    val lastDateMs: Long,
    val lastText: String,
    val lastOutgoing: Boolean,
    val lastStatus: MessageStatus,
    val lastSubscription: Int,
    val hasMessages: Boolean,
    val unread: Int,
    val pinned: Boolean,
    val muted: Boolean,
    /** The phone has nothing older. */
    val complete: Boolean,
    val members: List<String> = emptyList(),
    /** The last message has no text. */
    val lastMms: MmsKind? = null,
)

/** Part of a conversation, the oldest first. */
data class MessagePage(val messages: List<Message>, val hasOlder: Boolean, val hasNewer: Boolean)

/** A message that the user should be told about. */
data class Notice(val message: Long, val thread: Long, val address: String, val text: String, val subscription: Int, val mms: MmsKind? = null, val group: Boolean = false)

/** What to hand to the phone. */
data class OutgoingJob(val message: Long, val thread: Long, val clientId: String, val address: String, val text: String, val subscription: Int)

/** An SMS as the phone describes it. */
data class PhoneSms(
    val id: Long, val thread: Long, val address: String, val text: String, val dateMs: Long, val outgoing: Boolean, val status: MessageStatus, val subscription: Int,
) {
    companion object {
        fun of(sms: SmsMessage): PhoneSms {
            val (outgoing, status) = when (sms.box) {
                // Android keeps no delivery state in this box, so nothing more is claimed.
                SmsMessage.Box.SENT -> true to MessageStatus.SENT
                SmsMessage.Box.OUTBOX, SmsMessage.Box.QUEUED -> true to MessageStatus.SENDING
                SmsMessage.Box.FAILED -> true to MessageStatus.FAILED
                else -> false to MessageStatus.DELIVERED
            }
            return PhoneSms(sms.id, sms.threadId, sms.address, sms.body, sms.dateMs.coerceIn(0, MAX_DATE), outgoing, status, sms.subscriptionId)
        }
    }
}

/** A bound against dates that make no sense. */
internal const val MAX_DATE = 1L shl 52

data class MmsAttachment(val id: Long, val type: String, val size: Long, val name: String, val thumbnail: Boolean) {
    val isText get() = type.equals("text/plain", ignoreCase = true)
    val isPicture get() = type.startsWith("image/", ignoreCase = true)
    val isMovie get() = type.startsWith("video/", ignoreCase = true)
    val isSound get() = type.startsWith("audio/", ignoreCase = true)

    companion object {
        fun of(p: MmsPart) = MmsAttachment(p.id, p.contentType.take(100), p.size, p.name.take(200), p.thumbnail)
    }
}

/** What an MMS has beside its text. */
data class MmsContent(
    val id: Long, val dateMs: Long, val sender: String, val subject: String, val textCut: Boolean, val notDownloaded: Boolean, val parts: List<MmsAttachment>,
) {
    val attachments get() = parts.filterNot { it.isText }

    /** Where its files are kept here; Android may use the numbers of deleted ones again. */
    fun key(part: MmsAttachment) = "$dateMs-$id-${part.id}"
}

/** In a word, for lists and notifications. */
enum class MmsKind {
    PICTURES, MOVIE, SOUND, FILE, NOT_DOWNLOADED, EMPTY;

    companion object {
        fun of(content: MmsContent): MmsKind {
            val parts = content.attachments
            return when {
                content.notDownloaded -> NOT_DOWNLOADED
                parts.isEmpty() -> EMPTY
                parts.all { it.isPicture } -> PICTURES
                parts.all { it.isMovie } -> MOVIE
                parts.all { it.isSound } -> SOUND
                else -> FILE
            }
        }
    }
}

/** An MMS as the phone describes it. */
data class PhoneMms(
    val id: Long, val thread: Long, val dateMs: Long, val outgoing: Boolean, val status: MessageStatus, val subscription: Int, val sender: String, val recipients: List<String>,
    val group: Boolean, val subject: String, val text: String, val textCut: Boolean, val notDownloaded: Boolean, val parts: List<MmsAttachment>,
) {
    /** The other one of a conversation between two. */
    val address get() = if (outgoing) recipients.firstOrNull().orEmpty() else sender

    /** Everybody else, each once. */
    val members: List<String>
        get() = (listOf(sender).filter { it.isNotEmpty() } + recipients).fold(emptyList()) { known, a -> if (known.any { Addresses.same(it, a) }) known else known + a }

    val content get() = MmsContent(id, dateMs, sender, subject, textCut, notDownloaded, parts)

    companion object {
        /** Null for one without a date, which has no place. */
        fun of(m: MmsMessage): PhoneMms? {
            if (m.dateMs <= 0 || m.dateMs >= MAX_DATE) return null
            val (outgoing, status) = when (m.box) {
                SmsMessage.Box.SENT -> true to MessageStatus.SENT
                SmsMessage.Box.OUTBOX, SmsMessage.Box.QUEUED -> true to MessageStatus.SENDING
                SmsMessage.Box.FAILED -> true to MessageStatus.FAILED
                else -> false to MessageStatus.DELIVERED
            }
            return PhoneMms(
                m.id, m.threadId, m.dateMs, outgoing, status, m.subscriptionId, if (outgoing) "" else m.from.take(100), m.toList.take(100).map { it.take(100) }, m.group,
                m.subject.take(200), m.text.take(4000), m.textCut, m.notDownloaded, m.partsList.take(30).map(MmsAttachment::of),
            )
        }
    }
}

enum class CallKind { UNKNOWN, INCOMING, OUTGOING, MISSED, REJECTED, BLOCKED }

/** A row of the phone's call log. */
data class CallRow(
    val id: Long,
    /** Empty when withheld. */
    val address: String,
    val dateMs: Long,
    val durationS: Int,
    val kind: CallKind,
    val subscription: Int,
    /** Missed, and the user has not seen it in the list. */
    val isNew: Boolean,
)

data class PhoneCall(val id: Long, val address: String, val dateMs: Long, val durationS: Int, val kind: CallKind, val subscription: Int) {
    companion object {
        fun of(e: CallLogEntry): PhoneCall? {
            if (e.dateMs <= 0 || e.dateMs >= MAX_DATE) return null
            val kind = when (e.type) {
                CallLogEntry.Type.INCOMING -> CallKind.INCOMING
                CallLogEntry.Type.OUTGOING -> CallKind.OUTGOING
                CallLogEntry.Type.MISSED -> CallKind.MISSED
                CallLogEntry.Type.REJECTED -> CallKind.REJECTED
                CallLogEntry.Type.BLOCKED -> CallKind.BLOCKED
                else -> CallKind.UNKNOWN
            }
            return PhoneCall(e.id, e.address.take(64), e.dateMs, e.durationS, kind, e.subscriptionId)
        }
    }
}

/** [row] and [kind] are what EditContact needs; 0 and empty for a new one. */
data class ContactNumber(val number: String, val normalized: String = "", val label: String = "", val row: Long = 0, val kind: String = "")

data class ContactEmail(val address: String, val label: String = "", val row: Long = 0, val kind: String = "")

/** A contact of the phone. */
data class Contact(
    val key: String,
    val name: String,
    val numbers: List<ContactNumber>,
    val emails: List<ContactEmail> = emptyList(),
    val starred: Boolean = false,
    /** Opaque, for EditContact. Empty: cannot be edited. */
    val version: String = "",
    val hasPhoto: Boolean = false,
)

/** What rows.md distinguishes. */
enum class RowKind { SMS, MMS, CALL }

/** How the phone knows a row: by its id and its date together. */
data class RowId(val id: Long, val dateMs: Long, val address: String = "")

/** A row here that came from the phone; [local] is a message's or a call's id. */
data class KnownRow(val local: Long, val ref: RowId)

/** The newest received messages that the user has seen in a conversation. */
data class ReadBound(val phoneThread: Long, val sms: RowId?, val mms: RowId?)

/** What is asked of the phone, kept until it has answered: the same wish has the same id. */
data class RowDeletion(
    val id: String,
    val kind: RowKind,
    val rows: List<RowId>,
    /** Everything up to the one row, also what is not here. */
    val andOlder: Boolean = false,
    val phoneThread: Long = 0,
    /** What goes here when the phone has deleted it. */
    val locals: List<Long> = emptyList(),
    /** A conversation that goes as a whole. */
    val thread: Long? = null,
)

/** How far the contacts are synced. */
data class ContactProgress(
    val token: String = "",
    val generation: Int = 0,
    /** A sync from the beginning runs: what is not in it goes at its end. */
    val full: Boolean = false,
    val finishedAtMs: Long? = null,
) {
    fun startOver() = copy(token = "", generation = generation + 1, full = true)
}

/** Compares SMS addresses: phone numbers in different notations, short codes and sender names. */
object Addresses {
    /** What is sent to the phone: ASCII digits, no invisible characters, only what Android accepts. */
    fun cleaned(address: String): String {
        val ascii = ContactMatch.asciiDigits(address)
        if (ascii.any(Char::isLetter)) return ascii.trim()
        return ascii.filter { it in '0'..'9' || it in "+*#(). -" }.trim()
    }

    fun digits(text: String): String = ContactMatch.asciiDigits(text).filter { it in '0'..'9' }

    /** Sender names such as "MyBank" cannot be answered, and neither can a text without digits. */
    fun canReply(address: String): Boolean = address.none(Char::isLetter) && digits(address).isNotEmpty()

    /** Equal for addresses that may be the same; narrows the search before [same]. */
    fun key(address: String): String =
        if (address.any(Char::isLetter) || digits(address).isEmpty()) "n:" + address.trim().lowercase() else "d:" + digits(address).takeLast(6)

    /** "+98 912 555 0132", "0098 912…" and "0912 555 0132" are the same; two international numbers only when every digit is. */
    fun same(a: String, b: String): Boolean {
        if (key(a) != key(b)) return false
        if (key(a).startsWith("n:")) return true
        val first = Number.of(a)
        val second = Number.of(b)
        if (first.digits == second.digits) return first.international == second.international || first.digits.length >= 7
        if (first.international == second.international) return false
        val (international, national) = if (first.international) first.digits to second.digits else second.digits to first.digits
        // At least a subscriber number, and a country code of one to three digits before it (the trunk zero is gone).
        return national.length >= 7 && international.endsWith(national) && international.length - national.length in 1..4
    }

    fun isInternational(address: String): Boolean = key(address).startsWith("d:") && Number.of(address).international

    private class Number(val digits: String, val international: Boolean) {
        companion object {
            fun of(address: String): Number {
                val trimmed = cleaned(address)
                val all = digits(trimmed)
                return when {
                    trimmed.startsWith("+") -> Number(all, true)
                    all.startsWith("00") -> Number(all.drop(2), true)
                    else -> Number(if (all.startsWith("0")) all.drop(1) else all, false)
                }
            }
        }
    }
}
