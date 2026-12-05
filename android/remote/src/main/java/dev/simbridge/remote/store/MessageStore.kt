package dev.simbridge.remote.store

import kotlinx.coroutines.flow.Flow
import java.util.UUID

/** Messages and conversations (SMS, and MMS to look at). The rules are the iPhone's. */
class MessageStore(private val db: PhoneDb) {
    private val seal get() = db.seal

    private class Thread(
        val id: Long, var address: String, var phoneThread: Long, val grouped: Boolean, var members: List<String>, var hasMessages: Boolean, var lastDate: Long, var complete: Boolean,
        var removedThrough: Long,
    )

    private class Stored(
        val id: Long, val thread: Long, var date: Long, var order: Long, val text: String, val outgoing: Boolean, var status: MessageStatus, val sub: Int, var phoneId: Long,
        var phoneDate: Long, var client: String, var accepted: Boolean, var needsNew: Boolean, var unconfirmed: Boolean, var attempted: Long, var unread: Boolean,
        var announced: Boolean, var removed: Boolean, var wish: Boolean, val isMms: Boolean,
    )

    // ------------------------------------------------------------ rows

    private fun Sql.threads(where: String, vararg args: Any?): List<Thread> = query(
        "SELECT id, address, phone_thread, grouped, members, has_messages, last_date, complete, removed_through FROM threads WHERE $where", *args,
    ) {
        Thread(it.long(0), seal.openText(it.blob(1)), it.long(2), it.flag(3), members(it.blob(4)), it.flag(5), it.long(6), it.flag(7), it.long(8))
    }

    private fun Sql.thread(id: Long): Thread? = threads("id = ?", id).firstOrNull()

    private fun Sql.save(t: Thread) = exec(
        "UPDATE threads SET address = ?, phone_thread = ?, members = ?, complete = ?, removed_through = ? WHERE id = ?",
        seal.sealText(t.address), t.phoneThread, members(t.members), t.complete, t.removedThrough, t.id,
    )

    private fun members(sealed: ByteArray): List<String> =
        if (sealed.isEmpty()) emptyList() else seal.open(sealed)?.let { unpack(it) { readMany { readText() } } }.orEmpty()

    private fun members(list: List<String>): ByteArray = if (list.isEmpty()) ByteArray(0) else seal.seal(
        pack {
            writeInt(list.size)
            list.forEach { writeText(it) }
        },
    )

    private fun Sql.messages(where: String, vararg args: Any?): List<Stored> = query("SELECT $COLUMNS FROM messages WHERE $where", *args) {
        Stored(
            it.long(0), it.long(1), it.long(2), it.long(3), seal.openText(it.blob(4)), it.flag(5), MessageStatus.entries[it.int(6)], it.int(7), it.long(8), it.long(9), it.text(10),
            it.flag(11), it.flag(12), it.flag(13), it.long(14), it.flag(15), it.flag(16), it.flag(17), it.flag(18), it.flag(19),
        )
    }

    private fun Sql.message(id: Long): Stored? = messages("id = ?", id).firstOrNull()

    private fun Sql.add(
        thread: Long, date: Long, order: Long, text: String, outgoing: Boolean, status: MessageStatus, sub: Int, phoneId: Long = 0, phoneDate: Long = 0, client: String = "",
        accepted: Boolean = false, attempted: Long = 0, unread: Boolean = false, announced: Boolean = false, removed: Boolean = false, isMms: Boolean = false,
    ): Long = insert(
        "INSERT INTO messages (thread, date, ord, text, outgoing, status, sub, phone_id, phone_date, client, accepted, attempted, unread, announced, removed, is_mms) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        thread, date, order, seal.sealText(text), outgoing, status.ordinal, sub, phoneId, phoneDate, client, accepted, attempted, unread, announced, removed, isMms,
    )

    private fun Sql.save(m: Stored) = exec(
        "UPDATE messages SET date = ?, ord = ?, status = ?, phone_id = ?, phone_date = ?, client = ?, accepted = ?, needs_new = ?, unconfirmed = ?, attempted = ?, unread = ?, " +
            "announced = ? WHERE id = ?",
        m.date, m.order, m.status.ordinal, m.phoneId, m.phoneDate, m.client, m.accepted, m.needsNew, m.unconfirmed, m.attempted, m.unread, m.announced, m.id,
    )

    /** Copies the last message into its conversation. */
    private fun Sql.summarize(thread: Long) {
        val unread = query("SELECT count(*) FROM messages WHERE thread = ? AND unread = 1 AND removed = 0", thread) { it.long(0) }.single()
        val last = messages("thread = ? AND removed = 0 ORDER BY date DESC, ord DESC LIMIT 1", thread).firstOrNull()
        if (last == null) {
            exec("UPDATE threads SET has_messages = 0, pinned = 0, unread = ?, last_text = ?, last_message = 0 WHERE id = ?", unread, ByteArray(0), thread)
        } else {
            // The list shows two lines (four with large text).
            exec(
                "UPDATE threads SET has_messages = 1, unread = ?, last_date = ?, last_text = ?, last_outgoing = ?, last_status = ?, last_sub = ?, last_message = ? WHERE id = ?",
                unread, last.date, seal.sealText(last.text.take(300)), last.outgoing, last.status.ordinal, last.sub, last.id, thread,
            )
        }
    }

    private fun Sql.findOrCreate(address: String, phoneThread: Long): Thread {
        val candidates = threads("key = ? ORDER BY last_date DESC", seal.tag(Addresses.key(address))).filter { !it.grouped && Addresses.same(it.address, address) }
        val found = candidates.firstOrNull { phoneThread != 0L && it.phoneThread == phoneThread } ?: candidates.firstOrNull()
        if (found == null) {
            val id = insert(
                "INSERT INTO threads (address, key, phone_thread, members, last_text) VALUES (?, ?, ?, ?, ?)",
                seal.sealText(address), seal.tag(Addresses.key(address)), phoneThread, ByteArray(0), ByteArray(0),
            )
            return thread(id)!!
        }
        var changed = false
        if (phoneThread != 0L && found.phoneThread != phoneThread) {
            found.phoneThread = phoneThread
            found.complete = false
            changed = true
        }
        // The international form is exact: from now on a number of another country is not mistaken for this one.
        if (Addresses.isInternational(address) && !Addresses.isInternational(found.address)) {
            found.address = address
            changed = true
        }
        if (changed) save(found)
        return found
    }

    // ------------------------------------------------------------ messages of the phone

    sealed interface Received {
        /** New, or stored and not announced yet: tell the user, then [markAnnounced]. */
        data class Announce(val notice: Notice) : Received
        data class Known(val thread: Long?) : Received
    }

    /** Stores a pushed message; a repeat is known by the phone's id and date. [reading]: the conversation on the screen. [aside]: blocked, nobody is told. */
    fun receive(sms: PhoneSms, reading: Long?, aside: Boolean = false): Received = db.write(Table.MESSAGES) { sql ->
        val known = sql.find(sms)
        if (aside && !sms.outgoing) {
            if (known != null) {
                known.announced = true
                sql.save(known)
                return@write Received.Known(known.thread)
            }
            val thread = sql.findOrCreate(sms.address, sms.thread)
            sql.add(sms, thread.id, announced = true)
            sql.summarize(thread.id)
            return@write Received.Known(thread.id)
        }
        if (known != null) {
            val thread = sql.thread(known.thread)
            if (known.announced || known.removed || known.outgoing || thread == null) return@write Received.Known(known.thread)
            // It came with the history first, or the app ended before it was announced.
            if (!known.unread && thread.id != reading) {
                known.unread = true
                sql.save(known)
                sql.summarize(thread.id)
            }
            return@write Received.Announce(Notice(known.id, thread.id, thread.address, known.text, known.sub))
        }
        val thread = sql.findOrCreate(sms.address, sms.thread)
        val id = sql.add(sms, thread.id, unread = !sms.outgoing && thread.id != reading, announced = sms.outgoing)
        sql.summarize(thread.id)
        if (sms.outgoing) Received.Known(thread.id) else Received.Announce(Notice(id, thread.id, thread.address, sms.text, sms.subscription))
    }

    private fun Sql.add(sms: PhoneSms, thread: Long, unread: Boolean = false, announced: Boolean = false) =
        add(thread, sms.dateMs, sms.id, sms.text, sms.outgoing, sms.status, sms.subscription, sms.id, sms.dateMs, unread = unread, announced = announced)

    fun markAnnounced(id: Long) = db.write { it.exec("UPDATE messages SET announced = 1 WHERE id = ?", id) }

    class HistoryResult(val changed: Set<Long>, val added: Int)

    /** Old messages. They are never unread: the user may have read them on the phone long ago. */
    fun addHistory(page: List<PhoneSms>): HistoryResult = db.write(Table.MESSAGES) { sql ->
        val changed = HashSet<Long>()
        var added = 0
        for (sms in page) {
            val known = sql.find(sms)
            if (known != null) {
                if (known.removed) {
                    if (known.phoneDate == 0L) sql.exec("UPDATE messages SET phone_date = ? WHERE id = ?", sms.dateMs, known.id)
                } else if (adopt(sms, known)) {
                    sql.save(known)
                    changed += known.thread
                }
                continue
            }
            val thread = sql.findOrCreate(sms.address, sms.thread)
            if (sms.dateMs <= thread.removedThrough) continue
            // Not announced: if the phone pushes it later, it still counts as new.
            sql.add(sms, thread.id)
            changed += thread.id
            added++
        }
        changed.forEach { sql.summarize(it) }
        HistoryResult(changed, added)
    }

    /** The stored copy of a message of the phone, also when it was sent from here and the phone's row is new to us. */
    private fun Sql.find(sms: PhoneSms): Stored? {
        if (sms.id == 0L) {
            // No id: the content decides.
            return messages("phone_date = ? AND outgoing = ? AND is_mms = 0", sms.dateMs, sms.outgoing)
                .firstOrNull { it.text == sms.text && thread(it.thread)?.let { t -> Addresses.same(t.address, sms.address) } == true }
        }
        messages("phone_id = ? AND phone_date = ? LIMIT 1", sms.id, sms.dateMs).firstOrNull()?.let { return it }
        if (!sms.outgoing) return null
        // Sent from here: the phone dates its copy itself.
        messages("phone_id = ? AND outgoing = 1 AND client <> '' AND phone_date = 0", sms.id).firstOrNull { it.removed || it.text == sms.text }?.let { return it }
        return messages("phone_id = 0 AND outgoing = 1 AND client <> '' AND phone_date = 0 AND removed = 0 AND date BETWEEN ? AND ? ORDER BY date", sms.dateMs - COPY_MS, sms.dateMs + COPY_MS)
            .firstOrNull { m ->
                m.text == sms.text && (m.status != MessageStatus.FAILED || m.unconfirmed) && thread(m.thread)?.let { Addresses.same(it.address, sms.address) } == true
            }
    }

    /** Takes over what the phone knows better. True if something changed. */
    private fun adopt(sms: PhoneSms, m: Stored): Boolean {
        var changed = false
        if (m.phoneDate == 0L || m.phoneId == 0L) {
            m.phoneId = sms.id
            m.phoneDate = sms.dateMs
            m.date = sms.dateMs
            m.order = sms.id
            changed = true
        }
        // Its own reports know more than the phone's box; this only fills a gap.
        val open = m.status == MessageStatus.SENDING || (m.status == MessageStatus.FAILED && m.unconfirmed)
        if (sms.outgoing && open && sms.status != m.status && sms.status != MessageStatus.SENDING) {
            m.status = sms.status
            m.unconfirmed = false
            m.accepted = true
            m.needsNew = sms.status == MessageStatus.FAILED
            changed = true
        }
        return changed
    }

    /** Where to continue in the phone's history of a conversation: its thread and the date. Null: it has nothing more. */
    fun historyPosition(thread: Long): Pair<Long, Long>? = db.read { sql ->
        val t = sql.thread(thread)?.takeIf { it.phoneThread != 0L && !it.complete } ?: return@read null
        val oldest = sql.query("SELECT min(phone_date) FROM messages WHERE thread = ? AND phone_date > 0 AND removed = 0 AND is_mms = 0", thread) { it.long(0) }.single()
        if (oldest > 0) t.phoneThread to oldest else if (t.removedThrough > 0) null else t.phoneThread to 0L
    }

    fun markComplete(thread: Long) = db.write(Table.MESSAGES) { it.exec("UPDATE threads SET complete = 1 WHERE id = ?", thread) }

    // ------------------------------------------------------------ sending

    /** Null: there is nobody to send it to (a group, or it is gone). */
    fun addOutgoing(text: String, thread: Long, subscription: Int, now: Long): Long? = db.write(Table.MESSAGES) { sql ->
        val t = sql.thread(thread)?.takeIf { it.address.isNotEmpty() } ?: return@write null
        // Never above the message it answers, even when the two clocks differ.
        val date = if (t.hasMessages) maxOf(now, t.lastDate + 1) else now
        val id = sql.add(t.id, date, LOCAL_ORDER + now, text, true, MessageStatus.SENDING, subscription, client = UUID.randomUUID().toString(), announced = true)
        sql.summarize(t.id)
        id
    }

    /** Begins an attempt. Null: it is gone, or needs none. */
    fun beginAttempt(id: Long, now: Long): OutgoingJob? = db.write(Table.MESSAGES) { sql ->
        val m = sql.message(id)?.takeIf { it.outgoing && !it.removed && it.client.isNotEmpty() } ?: return@write null
        val t = sql.thread(m.thread) ?: return@write null
        when (m.status) {
            MessageStatus.SENDING -> Unit
            MessageStatus.FAILED -> {
                if (m.needsNew) {
                    // The phone keeps its row of the failed attempt; this keeps it out of the conversation.
                    if (m.phoneId > 0) sql.add(m.thread, m.date, m.order, "", true, MessageStatus.FAILED, m.sub, m.phoneId, m.phoneDate, m.client, removed = true)
                    m.client = UUID.randomUUID().toString()
                    m.phoneId = 0
                    m.phoneDate = 0
                }
                m.needsNew = false
                m.accepted = false
                m.unconfirmed = false
                m.status = MessageStatus.SENDING
            }
            else -> return@write null
        }
        m.attempted = now
        sql.save(m)
        sql.summarize(t.id)
        OutgoingJob(id, t.id, m.client, Addresses.cleaned(t.address), m.text, m.sub)
    }

    /** A failed message of the phone's own: sending it again makes a new one. Null: it is not that. */
    fun copyForRetry(id: Long, now: Long): Long? = db.write(Table.MESSAGES) { sql ->
        // Not its pictures as a text.
        val m = sql.message(id)?.takeIf { it.outgoing && it.client.isEmpty() && !it.removed && it.status == MessageStatus.FAILED && !it.isMms } ?: return@write null
        addOutgoing(m.text, m.thread, m.sub, now)
    }

    /** The phone took it over. */
    fun markAccepted(id: Long, clientId: String) = db.write { it.exec("UPDATE messages SET accepted = 1 WHERE id = ? AND client = ?", id, clientId) }

    fun isAccepted(id: Long): Boolean = db.read { it.message(id)?.accepted ?: true }

    /** The attempt failed. Null, and nothing changes, if the phone reported on it meanwhile. [unconfirmed]: no answer, the phone may have sent it. */
    fun markFailed(id: Long, clientId: String, unconfirmed: Boolean): Long? = db.write(Table.MESSAGES) { sql ->
        val m = sql.message(id)?.takeIf { it.client == clientId && !it.accepted && it.status == MessageStatus.SENDING } ?: return@write null
        m.status = MessageStatus.FAILED
        m.unconfirmed = unconfirmed
        sql.save(m)
        sql.summarize(m.thread)
        m.thread
    }

    /** A report about a message sent from here. Its conversation, or null when it is not known. */
    fun applyStatus(clientId: String, phoneId: Long, status: MessageStatus): Long? = if (clientId.isEmpty()) null else db.write(Table.MESSAGES) { sql ->
        val m = sql.messages("client = ? AND removed = 0 LIMIT 1", clientId).firstOrNull() ?: return@write null
        m.accepted = true
        if (phoneId > 0 && m.phoneId == 0L) {
            m.phoneId = phoneId
            m.order = phoneId
            // The history may have brought the same message before this report.
            sql.messages("phone_id = ? AND thread = ? AND outgoing = 1 AND client = '' AND is_mms = 0 AND id <> ?", phoneId, m.thread, m.id).filter { it.text == m.text }.forEach { twin ->
                m.phoneDate = twin.phoneDate
                m.date = twin.date
                sql.exec("DELETE FROM messages WHERE id = ?", twin.id)
            }
        }
        val forward = when (m.status) {
            MessageStatus.SENDING -> true
            MessageStatus.SENT -> status == MessageStatus.DELIVERED || status == MessageStatus.FAILED
            // From failed only when the failure was our own guess.
            MessageStatus.FAILED -> !m.needsNew && status != MessageStatus.SENDING
            MessageStatus.DELIVERED -> false
        }
        if (forward) {
            m.status = status
            m.unconfirmed = false
            m.needsNew = status == MessageStatus.FAILED
        }
        sql.save(m)
        sql.summarize(m.thread)
        m.thread
    }

    fun outgoing(clientId: String): OutgoingJob? = db.read { sql ->
        val m = sql.messages("client = ? AND removed = 0 LIMIT 1", clientId).firstOrNull() ?: return@read null
        sql.thread(m.thread)?.let { OutgoingJob(m.id, it.id, clientId, it.address, m.text, m.sub) }
    }

    class Interrupted(val id: Long, val clientId: String, val attemptedMs: Long)

    /** Messages whose attempt has no answer, the oldest first. */
    fun interrupted(): List<Interrupted> = db.read { sql ->
        sql.messages("outgoing = 1 AND status = 0 AND accepted = 0 AND client <> '' AND removed = 0 ORDER BY date").map { Interrupted(it.id, it.client, it.attempted) }
    }

    /** A text that the phone sends by itself at its time. Its copy may have come with the history already. */
    fun addScheduled(clientId: String, thread: Long, text: String, subscription: Int, sendAtMs: Long, now: Long) = db.write(Table.MESSAGES) { sql ->
        val t = sql.thread(thread) ?: return@write
        if (sql.messages("client = ? LIMIT 1", clientId).isNotEmpty()) return@write
        val copy = sql.messages("thread = ? AND outgoing = 1 AND client = '' AND removed = 0 AND is_mms = 0 AND date >= ? ORDER BY date", thread, sendAtMs - 120_000).firstOrNull { it.text == text }
        if (copy != null) {
            copy.client = clientId
            copy.accepted = true
            sql.save(copy)
            return@write
        }
        val date = minOf(now, maxOf(sendAtMs, if (t.hasMessages && t.lastDate < now) t.lastDate + 1 else sendAtMs))
        sql.add(thread, date, LOCAL_ORDER + date, text, true, MessageStatus.SENDING, subscription, client = clientId, accepted = true, attempted = now, announced = true)
        sql.summarize(thread)
    }

    // ------------------------------------------------------------ MMS

    class MmsResult(val changed: Set<Long>, val notices: List<Notice>, val droppedFiles: List<String>)

    /** [isNews]: pushed, so unread, and the user is told; what was pulled is history. [asides]: senders that are blocked. */
    fun addMms(list: List<PhoneMms>, isNews: Boolean, reading: Long?, asides: Set<String> = emptySet()): MmsResult = db.write(Table.MESSAGES) { sql ->
        val changed = HashSet<Long>()
        val notices = ArrayList<Notice>()
        for (mms in list) {
            val aside = !mms.group && mms.sender in asides
            val known = sql.query("SELECT message FROM mms WHERE mms_id = ? AND date = ?", mms.id, mms.dateMs) { it.long(0) }.firstOrNull()
            if (known != null) {
                val m = sql.message(known)?.takeIf { !it.removed } ?: continue
                if (mms.outgoing && m.status != mms.status) {
                    m.status = mms.status
                    sql.save(m)
                    sql.summarize(m.thread)
                    changed += m.thread
                }
                if (!isNews || mms.outgoing || m.announced || aside) continue
                if (!m.unread && m.thread != reading) {
                    m.unread = true
                    sql.save(m)
                    sql.summarize(m.thread)
                    changed += m.thread
                }
                notices += notice(m.id, m.thread, m.text, mms)
                continue
            }
            val thread = sql.findOrCreate(mms)
            // Deleted here.
            if (!isNews && mms.dateMs <= thread.removedThrough) continue
            if (!mms.notDownloaded) sql.dropNotice(mms)?.let { changed += it }
            val id = sql.add(
                thread.id, mms.dateMs, mms.id, mms.text, mms.outgoing, mms.status, mms.subscription, unread = isNews && !mms.outgoing && thread.id != reading && !aside,
                announced = mms.outgoing || aside, isMms = true,
            )
            sql.exec(
                "INSERT INTO mms (message, mms_id, date, phone_thread, not_downloaded, content) VALUES (?, ?, ?, ?, ?, ?)", id, mms.id, mms.dateMs, mms.thread, mms.notDownloaded,
                seal.seal(pack(mms.content)),
            )
            sql.summarize(thread.id)
            changed += thread.id
            if (isNews && !mms.outgoing && !aside) notices += notice(id, thread.id, mms.text, mms)
        }
        MmsResult(changed, notices, emptyList())
    }

    private fun notice(id: Long, thread: Long, text: String, mms: PhoneMms) = Notice(id, thread, mms.sender, text, mms.subscription, MmsKind.of(mms.content), mms.group)

    /** When its content comes under another id, the notice of it is at most 10 minutes older. The newest of them: each content has one. */
    private fun Sql.dropNotice(mms: PhoneMms): Long? {
        val message = query(
            "SELECT message FROM mms WHERE not_downloaded = 1 AND phone_thread = ? AND date BETWEEN ? AND ? ORDER BY date DESC LIMIT 1", mms.thread, mms.dateMs - COPY_MS, mms.dateMs,
        ) { it.long(0) }.firstOrNull() ?: return null
        val thread = message(message)?.thread
        exec("DELETE FROM messages WHERE id = ?", message)
        exec("DELETE FROM mms WHERE message = ?", message)
        thread?.let { summarize(it) }
        return thread
    }

    private fun Sql.findOrCreate(mms: PhoneMms): Thread {
        if (!mms.group) return findOrCreate(mms.address, mms.thread)
        val key = "g:${mms.thread}"
        val known = threads("grouped = 1 AND key = ?", key).firstOrNull()
        if (known != null) {
            val joined = known.members + mms.members.filter { new -> known.members.none { Addresses.same(it, new) } }
            if (joined.size != known.members.size) {
                known.members = joined
                save(known)
            }
            return known
        }
        val id = insert(
            "INSERT INTO threads (address, key, phone_thread, grouped, members, last_text) VALUES (?, ?, ?, 1, ?, ?)", ByteArray(0), key, mms.thread, members(mms.members), ByteArray(0),
        )
        return thread(id)!!
    }

    /** The whole text of one that came cut. */
    fun setText(message: Long, text: String) = db.write(Table.MESSAGES) { sql ->
        val m = sql.message(message)?.takeIf { it.isMms && !it.removed } ?: return@write
        val content = sql.content(message) ?: return@write
        sql.exec("UPDATE messages SET text = ? WHERE id = ?", seal.sealText(text), message)
        sql.exec("UPDATE mms SET content = ? WHERE message = ?", seal.seal(pack(content.copy(textCut = false))), message)
        sql.summarize(m.thread)
    }

    private fun Sql.content(message: Long): MmsContent? = query("SELECT content FROM mms WHERE message = ?", message) { content(it.blob(0)) }.firstOrNull()

    private fun content(sealed: ByteArray): MmsContent? = seal.open(sealed)?.let {
        unpack(it) {
            MmsContent(readLong(), readLong(), readText(), readText(), readBoolean(), readBoolean(), readMany { MmsAttachment(readLong(), readText(), readLong(), readText(), readBoolean()) })
        }
    }

    private fun pack(c: MmsContent): ByteArray = pack {
        writeLong(c.id)
        writeLong(c.dateMs)
        writeText(c.sender)
        writeText(c.subject)
        writeBoolean(c.textCut)
        writeBoolean(c.notDownloaded)
        writeInt(c.parts.size)
        for (p in c.parts) {
            writeLong(p.id)
            writeText(p.type)
            writeLong(p.size)
            writeText(p.name)
            writeBoolean(p.thumbnail)
        }
    }

    // ------------------------------------------------------------ conversations

    private fun Sql.conversations(where: String, vararg args: Any?): List<Conversation> = query(
        "SELECT id, address, phone_thread, last_date, last_text, last_outgoing, last_status, last_sub, has_messages, unread, pinned, muted, complete, members, last_message, grouped " +
            "FROM threads WHERE $where", *args,
    ) {
        Conversation(
            it.long(0), seal.openText(it.blob(1)), it.long(2), it.long(3), seal.openText(it.blob(4)), it.flag(5), MessageStatus.entries[it.int(6)], it.int(7), it.flag(8), it.int(9),
            it.flag(10), it.flag(11), it.flag(12), members(it.blob(13)),
        ) to it.long(14)
    }.map { (c, last) -> if (!c.hasMessages || c.lastText.isNotEmpty()) c else c.copy(lastMms = content(last)?.let(MmsKind::of)) }

    /** Pinned ones first, then the newest. */
    fun conversations(limit: Int = 500): List<Conversation> = db.read { sql ->
        sql.conversations("has_messages = 1 AND pinned = 1 ORDER BY last_date DESC") + sql.conversations("has_messages = 1 AND pinned = 0 ORDER BY last_date DESC LIMIT ?", limit)
    }

    fun watchConversations(limit: Int = 500): Flow<List<Conversation>> = db.watch(Table.MESSAGES) { conversations(limit) }

    fun conversation(id: Long): Conversation? = db.read { it.conversations("id = ?", id).firstOrNull() }

    fun watchConversation(id: Long): Flow<Conversation?> = db.watch(Table.MESSAGES) { conversation(id) }

    /** The conversation with this address; a new one is not in the list until it has a message. */
    fun open(address: String): Long = db.write(Table.MESSAGES) { it.findOrCreate(Addresses.cleaned(address), 0).id }

    /** Null: there is none. */
    fun find(address: String): Long? = db.read { sql ->
        sql.threads("key = ? AND grouped = 0", seal.tag(Addresses.key(address))).firstOrNull { Addresses.same(it.address, address) }?.id
    }

    /** The user has written in it. */
    fun hasOutgoing(thread: Long): Boolean = db.read { it.query("SELECT 1 FROM messages WHERE thread = ? AND outgoing = 1 AND removed = 0 LIMIT 1", thread) { 1 }.isNotEmpty() }

    fun unreadCount(): Int = db.read { sql -> sql.query("SELECT count(*) FROM messages WHERE unread = 1 AND removed = 0") { it.int(0) }.single() }

    fun watchUnread(): Flow<Int> = db.watch(Table.MESSAGES) { unreadCount() }

    fun unreadIds(thread: Long): List<Long> = db.read { it.query("SELECT id FROM messages WHERE thread = ? AND unread = 1 AND removed = 0", thread) { r -> r.long(0) } }

    /** True if there was something unread. */
    fun markRead(thread: Long): Boolean = db.write(Table.MESSAGES) { sql ->
        val unread = sql.query("SELECT id FROM messages WHERE thread = ? AND unread = 1", thread) { it.long(0) }
        if (unread.isEmpty()) return@write false
        sql.exec("UPDATE messages SET unread = 0, wish = 0 WHERE thread = ? AND unread = 1", thread)
        sql.summarize(thread)
        true
    }

    /** The newest message is unread because the user wants it, whatever the phone says. */
    fun markUnread(thread: Long) = db.write(Table.MESSAGES) { sql ->
        val last = sql.messages("thread = ? AND removed = 0 ORDER BY date DESC, ord DESC LIMIT 1", thread).firstOrNull() ?: return@write
        sql.exec("UPDATE messages SET unread = 1, wish = 1 WHERE id = ?", last.id)
        sql.summarize(thread)
    }

    fun setPinned(thread: Long, on: Boolean) = db.write(Table.MESSAGES) { it.exec("UPDATE threads SET pinned = ? WHERE id = ?", on, thread) }

    /** Without notifications. */
    fun setMuted(thread: Long, on: Boolean) = db.write(Table.MESSAGES) { it.exec("UPDATE threads SET muted = ? WHERE id = ?", on, thread) }

    fun isMuted(thread: Long): Boolean = db.read { sql -> sql.query("SELECT muted FROM threads WHERE id = ?", thread) { it.flag(0) }.firstOrNull() ?: false }

    private fun Sql.shown(found: List<Stored>): List<Message> {
        val mms = found.filter { it.isMms }.map { it.id }
        val contents = HashMap<Long, MmsContent>()
        if (mms.isNotEmpty()) query("SELECT message, content FROM mms WHERE message IN ${mms.sqlList()}") { it.long(0) to content(it.blob(1)) }.forEach { (id, c) -> if (c != null) contents[id] = c }
        return found.map { Message(it.id, it.thread, it.date, it.order, it.text, it.outgoing, it.status, it.unconfirmed, it.sub, it.unread, contents[it.id]) }
    }

    /** The newest messages of a conversation. */
    fun latest(thread: Long, limit: Int): MessagePage = older(thread, null, limit)

    fun watchLatest(thread: Long, limit: Int): Flow<MessagePage> = db.watch(Table.MESSAGES) { latest(thread, limit) }

    /** The messages before a place. */
    fun older(thread: Long, than: Cursor?, limit: Int): MessagePage = db.read { sql ->
        val date = than?.dateMs ?: Long.MAX_VALUE
        val order = than?.order ?: Long.MAX_VALUE
        val found = sql.messages(
            "thread = ? AND removed = 0 AND (date < ? OR (date = ? AND ord < ?)) ORDER BY date DESC, ord DESC LIMIT ?", thread, date, date, order, limit + 1,
        )
        MessagePage(sql.shown(found.take(limit).reversed()), found.size > limit, than != null)
    }

    /** The messages from a place on, that one included. */
    fun newer(thread: Long, from: Cursor, limit: Int): MessagePage = db.read { sql ->
        val found = sql.messages("thread = ? AND removed = 0 AND (date > ? OR (date = ? AND ord >= ?)) ORDER BY date, ord LIMIT ?", thread, from.dateMs, from.dateMs, from.order, limit + 1)
        MessagePage(sql.shown(found.take(limit)), false, found.size > limit)
    }

    fun message(id: Long): Message? = db.read { sql -> sql.message(id)?.takeUnless { it.removed }?.let { sql.shown(listOf(it)).single() } }

    /** Messages that contain the text, the newest first. The texts are encrypted, so they are read in parts. */
    fun search(text: String, limit: Int = 60, matches: (String, String) -> Boolean = { whole, part -> whole.contains(part, ignoreCase = true) }): List<Message> {
        if (text.isBlank()) return emptyList()
        val found = ArrayList<Message>()
        var before = Cursor(Long.MAX_VALUE, Long.MAX_VALUE)
        while (found.size < limit) {
            val part = db.read { sql ->
                sql.shown(sql.messages("removed = 0 AND (date < ? OR (date = ? AND ord < ?)) ORDER BY date DESC, ord DESC LIMIT $PART", before.dateMs, before.dateMs, before.order))
            }
            part.filterTo(found) { matches(it.text, text) }
            if (part.size < PART) break
            before = part.last().cursor
        }
        return found.take(limit)
    }

    // ------------------------------------------------------------ reading and deleting (rows.md)

    private class Content(val message: Long, val mmsId: Long, val date: Long, val phoneThread: Long)

    private fun Sql.contents(where: String, vararg args: Any?) =
        query("SELECT message, mms_id, date, mms.phone_thread FROM mms WHERE $where", *args) { Content(it.long(0), it.long(1), it.long(2), it.long(3)) }

    private val order = compareBy<KnownRow>({ it.ref.id }, { it.ref.dateMs })

    /** Everything of one kind that came from the phone and is not deleted here, by ascending id. */
    fun knownRows(kind: RowKind): List<KnownRow> = db.read { sql ->
        when (kind) {
            RowKind.SMS -> sql.query("SELECT id, phone_id, phone_date FROM messages WHERE removed = 0 AND phone_id > 0 AND phone_date > 0") { KnownRow(it.long(0), RowId(it.long(1), it.long(2))) }
            RowKind.MMS -> sql.contents("mms_id > 0 AND message IN (SELECT id FROM messages WHERE removed = 0)").map { KnownRow(it.message, RowId(it.mmsId, it.date)) }
            RowKind.CALL -> emptyList()
        }.sortedWith(order)
    }

    /** Received and unread here, without those that the user marked unread. */
    fun unreadRows(kind: RowKind): List<KnownRow> = db.read { sql ->
        when (kind) {
            RowKind.SMS -> sql.query("SELECT id, phone_id, phone_date FROM messages WHERE unread = 1 AND wish = 0 AND removed = 0 AND outgoing = 0 AND phone_id > 0 AND phone_date > 0") {
                KnownRow(it.long(0), RowId(it.long(1), it.long(2)))
            }
            RowKind.MMS -> sql.contents("mms_id > 0 AND message IN (SELECT id FROM messages WHERE unread = 1 AND wish = 0 AND removed = 0 AND outgoing = 0)")
                .map { KnownRow(it.message, RowId(it.mmsId, it.date)) }
            RowKind.CALL -> emptyList()
        }.sortedWith(order)
    }

    /** Read on the phone. The conversations that changed. */
    fun markMessagesRead(ids: List<Long>): Set<Long> = db.write(Table.MESSAGES) { sql ->
        val threads = HashSet<Long>()
        for (id in ids) sql.message(id)?.takeIf { it.unread }?.let {
            sql.exec("UPDATE messages SET unread = 0 WHERE id = ?", id)
            threads += it.thread
        }
        threads.forEach { sql.summarize(it) }
        threads
    }

    /**
     * Received and unread here in the phone's conversation [phoneThread], neither newer nor of a larger id than what another device read (several.md). Without those
     * that the user wants unread here.
     */
    fun unreadUpTo(phoneThread: Long, sms: RowId?, mms: RowId?): List<Long> = db.read { sql ->
        val found = ArrayList<Long>()
        if (sms != null) {
            found += sql.query(
                "SELECT id FROM messages WHERE thread IN (SELECT id FROM threads WHERE phone_thread = ?) AND unread = 1 AND wish = 0 AND removed = 0 AND outgoing = 0 " +
                    "AND phone_id > 0 AND phone_id <= ? AND phone_date > 0 AND phone_date <= ?",
                phoneThread, sms.id, sms.dateMs,
            ) { it.long(0) }
        }
        if (mms != null) {
            found += sql.contents(
                "phone_thread = ? AND mms_id > 0 AND mms_id <= ? AND date <= ? AND message IN (SELECT id FROM messages WHERE unread = 1 AND wish = 0 AND removed = 0 AND outgoing = 0)",
                phoneThread, mms.id, mms.dateMs,
            ).map { it.message }
        }
        found
    }

    /** The newest received messages here; null when the phone has none of them. */
    fun readBound(thread: Long): ReadBound? = db.read { sql ->
        val t = sql.thread(thread) ?: return@read null
        val sms = sql.messages("thread = ? AND outgoing = 0 AND removed = 0 AND phone_id > 0 AND phone_date > 0 ORDER BY phone_date DESC, phone_id DESC LIMIT 1", thread).firstOrNull()
        val mms = sql.contents("mms_id > 0 AND message IN (SELECT id FROM messages WHERE thread = ? AND outgoing = 0 AND removed = 0) ORDER BY date DESC, mms_id DESC LIMIT 1", thread).firstOrNull()
        val phoneThread = if (sms != null && t.phoneThread > 0) t.phoneThread else mms?.phoneThread ?: 0
        if (phoneThread <= 0 || (sms == null && mms == null)) null
        else ReadBound(phoneThread, sms?.let { RowId(it.phoneId, it.phoneDate) }, mms?.takeIf { it.phoneThread == phoneThread }?.let { RowId(it.mmsId, it.date) })
    }

    class Removal(val threads: Set<Long>, val files: List<String>)

    /**
     * Messages that are gone, here or on the phone. Their identity stays, without content, so that no repeat brings them back.
     * [whole]: a conversation that goes as a whole: what is older than them does not come either.
     */
    fun remove(ids: List<Long>, whole: Long? = null): Removal = db.write(Table.MESSAGES) { sql ->
        val threads = HashSet<Long>()
        val files = ArrayList<String>()
        for (id in ids) {
            val m = sql.message(id)?.takeIf { !it.removed } ?: continue
            if (m.isMms) sql.content(id)?.let { c ->
                files += c.parts.map(c::key)
                sql.exec("UPDATE mms SET content = ? WHERE message = ?", ByteArray(0), id)
            }
            if (whole == m.thread) sql.exec("UPDATE threads SET removed_through = max(removed_through, ?) WHERE id = ?", maxOf(m.phoneDate, if (m.isMms) m.date else 0), m.thread)
            sql.exec("UPDATE messages SET removed = 1, unread = 0, wish = 0, text = ? WHERE id = ?", ByteArray(0), id)
            threads += m.thread
        }
        threads.forEach { sql.summarize(it) }
        Removal(threads, files)
    }

    /** A conversation, on this phone only. The phone keeps its copy, and it does not come back from there. */
    fun deleteConversation(thread: Long): Removal = db.write(Table.MESSAGES) { sql ->
        val removal = remove(sql.query("SELECT id FROM messages WHERE thread = ? AND removed = 0", thread) { it.long(0) }, whole = thread)
        sql.exec("UPDATE threads SET muted = 0 WHERE id = ?", thread)
        removal
    }

    /** What has to be asked of the phone to delete these, and what it never had. */
    fun deletions(ids: List<Long>): Pair<List<RowDeletion>, List<Long>> = db.read { sql ->
        val sms = ArrayList<KnownRow>()
        val mms = ArrayList<KnownRow>()
        val here = ArrayList<Long>()
        for (id in ids) {
            val m = sql.message(id)?.takeIf { !it.removed } ?: continue
            if (m.isMms) {
                val c = sql.contents("message = ?", id).firstOrNull()
                if (c != null && c.mmsId > 0) mms += KnownRow(id, RowId(c.mmsId, c.date)) else here += id
            } else if (m.phoneId > 0 && m.phoneDate > 0) {
                sms += KnownRow(id, RowId(m.phoneId, m.phoneDate, sql.thread(m.thread)?.address.orEmpty()))
            } else {
                here += id
            }
        }
        (deletionsOf(RowKind.SMS, sms) + deletionsOf(RowKind.MMS, mms)) to here
    }

    /** A whole conversation, up to the newest that is here. */
    fun deletionsOfConversation(thread: Long): Pair<List<RowDeletion>, List<Long>> = db.read { sql ->
        val t = sql.thread(thread) ?: return@read emptyList<RowDeletion>() to emptyList<Long>()
        val all = sql.messages("thread = ? AND removed = 0", thread)
        val mms = sql.contents("mms_id > 0 AND message IN (SELECT id FROM messages WHERE thread = ? AND removed = 0)", thread)
        val sms = all.filter { it.phoneId > 0 && it.phoneDate > 0 }
        val there = ArrayList<RowDeletion>()
        if (t.phoneThread > 0) sms.maxWithOrNull(compareBy({ it.phoneDate }, { it.phoneId }))?.let { newest ->
            there += RowDeletion(
                UUID.randomUUID().toString(), RowKind.SMS, listOf(RowId(newest.phoneId, newest.phoneDate, t.address)), andOlder = true, phoneThread = t.phoneThread,
                locals = sms.map { it.id }, thread = thread,
            )
        }
        mms.filter { it.phoneThread > 0 }.maxWithOrNull(compareBy({ it.date }, { it.mmsId }))?.let { newest ->
            there += RowDeletion(
                UUID.randomUUID().toString(), RowKind.MMS, listOf(RowId(newest.mmsId, newest.date)), andOlder = true, phoneThread = newest.phoneThread,
                locals = mms.filter { it.phoneThread == newest.phoneThread }.map { it.message }, thread = thread,
            )
        }
        val covered = there.flatMap { it.locals }.toSet()
        there to all.filter { it.id !in covered && (there.isEmpty() || !it.isMms) }.map { it.id }
    }

    /** Of these, the ones with such an id on the phone. */
    fun withPhoneIds(ids: List<Long>, kind: RowKind, phoneIds: Set<Long>): Set<Long> = if (ids.isEmpty() || phoneIds.isEmpty()) emptySet() else db.read { sql ->
        when (kind) {
            RowKind.SMS -> sql.query("SELECT id, phone_id FROM messages WHERE id IN ${ids.sqlList()}") { it.long(0) to it.long(1) }
            RowKind.MMS -> sql.contents("message IN ${ids.sqlList()}").map { it.message to it.mmsId }
            RowKind.CALL -> emptyList()
        }.filter { it.second in phoneIds }.map { it.first }.toSet()
    }

    // ------------------------------------------------------------ backup

    /** A conversation as a backup has it. */
    class SavedThread(val id: Long, val address: String, val phoneThread: Long, val pinned: Boolean, val complete: Boolean, val members: List<String>, val muted: Boolean)

    /** A text as a backup has it; pictures of MMS are not in a backup. */
    class SavedMessage(
        val thread: Long, val dateMs: Long, val order: Long, val text: String, val outgoing: Boolean, val status: MessageStatus, val subscription: Int, val phoneId: Long,
        val phoneDateMs: Long,
    )

    /** Of conversations with texts. */
    fun savedThreads(): List<SavedThread> = db.read { sql ->
        sql.query("SELECT id, address, phone_thread, pinned, complete, members, muted FROM threads WHERE has_messages = 1 ORDER BY id") {
            SavedThread(it.long(0), seal.openText(it.blob(1)), it.long(2), it.flag(3), it.flag(4), members(it.blob(5)), it.flag(6))
        }
    }

    /** SMS, oldest first, without what was deleted. */
    fun savedMessages(offset: Int, limit: Int): List<SavedMessage> = db.read { sql ->
        sql.messages("removed = 0 AND is_mms = 0 ORDER BY date, ord, id LIMIT ? OFFSET ?", limit, offset).map {
            SavedMessage(it.thread, it.date, it.order, it.text, it.outgoing, it.status, it.sub, it.phoneId, it.phoneDate)
        }
    }

    /** Pinned and muted come back with a restored conversation. */
    fun restoreWishes(address: String, pinned: Boolean, muted: Boolean) {
        if (!pinned && !muted) return
        val id = find(address) ?: return
        if (pinned) setPinned(id, true)
        if (muted) setMuted(id, true)
    }

    companion object {
        /** The order of messages that the phone has not numbered yet: after everything it has. */
        private const val LOCAL_ORDER = 1L shl 52
        private const val COPY_MS = 600_000L
        private const val PART = 500
        private const val DELETION_PART = 100
        private const val COLUMNS =
            "id, thread, date, ord, text, outgoing, status, sub, phone_id, phone_date, client, accepted, needs_new, unconfirmed, attempted, unread, announced, removed, wish, is_mms"

        internal fun deletionsOf(kind: RowKind, rows: List<KnownRow>): List<RowDeletion> =
            rows.chunked(DELETION_PART) { part -> RowDeletion(UUID.randomUUID().toString(), kind, part.map { it.ref }, locals = part.map { it.local }) }
    }
}
