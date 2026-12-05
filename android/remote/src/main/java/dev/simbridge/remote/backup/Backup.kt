package dev.simbridge.remote.backup

import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallStore
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.PhoneCall
import dev.simbridge.remote.store.PhoneSms
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Messages and the call list in an encrypted file, and out of one, as the iPhone's Backup (`docs/backup-format.md`). Pictures of MMS, contacts and settings are not in it:
 * the phone has them. Made and read only by the user's hand. Blocking; not on the engines' thread.
 */
class Backup(private val messages: MessageStore, private val calls: CallStore, phoneId: String, private val iterations: Int = BackupFile.ITERATIONS) {
    data class Counts(val threads: Int = 0, val messages: Int = 0, val calls: Int = 0)

    /** What a file holds; nothing of it is here yet. */
    data class Found(val createdMs: Long, val counts: Counts, val samePhone: Boolean)

    /** A digest of the SIM phone's pairing here: with the same one, its numbers of messages still mean something. Not the iPhone's digest, so a file of the other app counts as of another phone. */
    private val identity: ByteArray = MessageDigest.getInstance("SHA-256").digest("simbridge-second-backup:$phoneId".toByteArray())

    fun make(out: OutputStream, passphrase: String, nowMs: Long): Counts {
        val writer = BackupFile.Writer(out, passphrase, iterations)
        writer.line(Json.write(mapOf("head" to mapOf("version" to 1L, "created" to nowMs / 1000.0, "phone" to Base64.getEncoder().encodeToString(identity)))))
        val ids = HashMap<Long, String>()
        val threads = messages.savedThreads()
        for (t in threads) {
            val id = UUID.randomUUID().toString().uppercase()
            ids[t.id] = id
            val line = mutableMapOf<String, Any?>("id" to id, "address" to if (t.members.isEmpty()) t.address else "", "phoneID" to t.phoneThread, "isPinned" to t.pinned, "isComplete" to t.complete)
            if (t.members.isNotEmpty()) line["members"] = t.members
            if (t.muted) line["isMuted"] = true
            writer.line(Json.write(mapOf("thread" to line)))
        }
        var count = 0
        while (true) {
            val part = messages.savedMessages(count, PART)
            for (m in part) {
                val thread = ids[m.thread] ?: continue
                writer.line(
                    Json.write(
                        mapOf(
                            "message" to mapOf(
                                "thread" to thread, "date" to m.dateMs / 1000.0, "order" to m.order, "text" to m.text, "isOutgoing" to m.outgoing, "status" to m.status.ordinal.toLong(),
                                "subscription" to m.subscription.toLong(), "phoneID" to m.phoneId, "phoneDateMs" to m.phoneDateMs,
                            ),
                        ),
                    ),
                )
                count++
            }
            if (part.size < PART) break
        }
        // Without a conversation a message is not written; the counts are what is in the file.
        val written = count
        var callCount = 0
        for ((phoneId, c) in calls.saved()) {
            writer.line(
                Json.write(
                    mapOf(
                        "call" to mapOf(
                            "phoneID" to phoneId, "dateMs" to c.dateMs, "address" to c.address, "seconds" to c.durationS.toLong(), "kind" to kindNumber(c.kind), "subscription" to c.subscription.toLong(),
                        ),
                    ),
                ),
            )
            callCount++
        }
        val counts = Counts(threads.size, written, callCount)
        writer.line(Json.write(mapOf("end" to mapOf("threads" to counts.threads.toLong(), "messages" to counts.messages.toLong(), "calls" to counts.calls.toLong()))))
        writer.finish()
        return counts
    }

    /** Reads the whole file before anything of it counts. Throws [BackupFile.Problem]. */
    fun check(input: () -> InputStream, passphrase: String): Found {
        var head: Map<*, *>? = null
        var end: Counts? = null
        var threads = 0
        var count = 0
        var callCount = 0
        input().use { stream ->
            BackupFile.read(stream, passphrase) { text ->
                if (end != null) throw damaged()
                val line = parse(text)
                (line["head"] as? Map<*, *>)?.let {
                    if (head != null) throw damaged()
                    if ((it["version"] as? Long) != 1L) throw BackupFile.Problem(BackupFile.Problem.Kind.TOO_NEW)
                    head = it
                    return@read
                }
                if (head == null) throw damaged()
                if (line["thread"] is Map<*, *>) threads++
                if (line["message"] is Map<*, *>) count++
                if (line["call"] is Map<*, *>) callCount++
                (line["end"] as? Map<*, *>)?.let { end = Counts(int(it["threads"]), int(it["messages"]), int(it["calls"])) }
            }
        }
        val first = head ?: throw damaged()
        if (end != Counts(threads, count, callCount)) throw damaged()
        val phone = (first["phone"] as? String)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        return Found(((first["created"] as? Number)?.toDouble() ?: 0.0).times(1000).toLong(), end!!, phone != null && phone.contentEquals(identity))
    }

    /** After the user's yes, of a file that [check] has read. What is here already stays as it is; doing it twice changes nothing. Nothing is unread or announced. */
    fun restore(input: () -> InputStream, passphrase: String, samePhone: Boolean): Counts {
        val threads = HashMap<String, Map<*, *>>()
        val sms = ArrayList<PhoneSms>()
        val phoneCalls = ArrayList<PhoneCall>()
        var added = Counts()
        fun flush() {
            if (sms.isNotEmpty()) added = added.copy(messages = added.messages + messages.addHistory(sms).added)
            sms.clear()
            if (phoneCalls.isNotEmpty() && calls.add(phoneCalls, null).changed) added = added.copy(calls = added.calls + phoneCalls.size)
            phoneCalls.clear()
        }
        input().use { stream ->
            BackupFile.read(stream, passphrase) { text ->
                val line = parse(text)
                (line["thread"] as? Map<*, *>)?.let { t -> (t["id"] as? String)?.let { threads[it] = t } }
                (line["message"] as? Map<*, *>)?.let { m -> message(m, threads, samePhone)?.let(sms::add) }
                (line["call"] as? Map<*, *>)?.let { c -> call(c, samePhone)?.let(phoneCalls::add) }
                if (sms.size + phoneCalls.size >= PART) flush()
            }
        }
        flush()
        for (t in threads.values) {
            val address = t["address"] as? String ?: continue
            if (address.isNotEmpty()) messages.restoreWishes(address, t["isPinned"] == true, t["isMuted"] == true)
        }
        return added.copy(threads = threads.size)
    }

    /** Groups and pictures stay out: their MMS cannot be fetched again from here. */
    private fun message(m: Map<*, *>, threads: Map<String, Map<*, *>>, samePhone: Boolean): PhoneSms? {
        if (m["mms"] != null) return null
        val thread = threads[m["thread"] as? String] ?: return null
        val address = (thread["address"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val text = m["text"] as? String ?: return null
        val phoneDate = long(m["phoneDateMs"])
        val date = phoneDate.takeIf { it > 0 } ?: ((m["date"] as? Number)?.toDouble()?.times(1000)?.toLong() ?: return null)
        val status = MessageStatus.entries.getOrNull(int(m["status"])) ?: MessageStatus.DELIVERED
        // What was on its way is not confirmed.
        val shown = if (status == MessageStatus.SENDING) MessageStatus.FAILED else status
        return PhoneSms(
            if (samePhone) long(m["phoneID"]) else 0, if (samePhone) long(thread["phoneID"]) else 0, address, text.take(LONGEST_TEXT), date, m["isOutgoing"] == true, shown,
            int(m["subscription"]),
        )
    }

    private fun call(c: Map<*, *>, samePhone: Boolean): PhoneCall? {
        val date = long(c["dateMs"]).takeIf { it > 0 } ?: return null
        val kind = when (int(c["kind"])) {
            1 -> CallKind.INCOMING
            2 -> CallKind.OUTGOING
            3 -> CallKind.MISSED
            4 -> CallKind.REJECTED
            5 -> CallKind.BLOCKED
            else -> CallKind.UNKNOWN
        }
        return PhoneCall(if (samePhone) long(c["phoneID"]) else 0, (c["address"] as? String).orEmpty().take(64), date, int(c["seconds"]), kind, int(c["subscription"]))
    }

    private fun kindNumber(kind: CallKind): Long = when (kind) {
        CallKind.INCOMING -> 1
        CallKind.OUTGOING -> 2
        CallKind.MISSED -> 3
        CallKind.REJECTED -> 4
        CallKind.BLOCKED -> 5
        CallKind.UNKNOWN -> 0
    }

    private fun parse(text: String): Map<*, *> = try {
        Json.read(text) as? Map<*, *> ?: throw damaged()
    } catch (_: Json.Malformed) {
        throw damaged()
    }

    private fun damaged() = BackupFile.Problem(BackupFile.Problem.Kind.DAMAGED)
    private fun long(v: Any?): Long = (v as? Number)?.toLong() ?: 0
    private fun int(v: Any?): Int = (v as? Number)?.toInt() ?: 0

    private companion object {
        const val PART = 500
        const val LONGEST_TEXT = 100_000
    }
}
