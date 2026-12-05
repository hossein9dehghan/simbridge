package dev.simbridge.link.contacts

import dev.simbridge.link.rows.WishMemory
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.ContactSaved
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SaveContact
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * Saves contacts for the iPhones (`sync.md`), each wish once: the client id is in [file] before the contact is made, and
 * the id of what was made after it. If this process dies in between, a repeat looks for that contact among what is newer
 * than the mark it left. Names and numbers are not stored.
 *
 * Not thread-safe: use from one thread.
 */
internal class ContactSaver(
    private val book: ContactBook,
    private val file: AtomicTextFile,
    private val clock: LinkClock,
    private val remembered: Int = MAX_REMEMBERED,
    /** The edits that were written. Null: contacts cannot be edited. */
    private val edits: WishMemory? = null,
) {
    /** [entry] 0: begun, and what is newer than [mark] may be it. */
    private class Wish(val peer: String, val id: String, val mark: Long, val entry: Long)

    private var loaded: LinkedHashMap<Pair<String, String>, Wish>? = null

    /** When each iPhone saved, for the limits. */
    private val times = HashMap<String, ArrayDeque<Long>>()

    fun onRequest(request: LinkRequest) {
        val save = request.envelope.saveContact
        val contact = check(save) ?: return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        try {
            book.checkPermission()
            val peer = peerTag(request.session.peerStaticKey)
            val old = wishes()[peer to save.clientId]
            when {
                old != null && old.entry != 0L -> answer(request, book.lookupKey(old.entry))
                !allowed(peer) -> request.error(ProtoError.Code.BUSY)
                save.lookupKey.isNotEmpty() -> answer(request, add(save.lookupKey, contact.numbers))
                else -> answer(request, create(Wish(peer, save.clientId, old?.mark ?: book.newestEntry(), 0), contact, repeated = old != null))
            }
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
        }
    }

    /** EditContact and StarContact. */
    fun onEdit(request: LinkRequest) {
        if (edits == null) return run { request.error(ProtoError.Code.UNSUPPORTED) }
        try {
            if (request.envelope.hasStarContact()) star(request) else edit(request, edits)
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
        }
    }

    private fun star(request: LinkRequest) {
        val wish = request.envelope.starContact
        if (wish.lookupKey.length !in 1..MAX_KEY) return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        book.checkPermission()
        if (!allowed(peerTag(request.session.peerStaticKey))) return run { request.error(ProtoError.Code.BUSY) }
        answer(request, book.star(wish.lookupKey, wish.starred))
    }

    /** What is as it should be already needs no memory, no lock and no limit. */
    private fun edit(request: LinkRequest, edits: WishMemory) {
        val wish = request.envelope.editContact
        val wanted = ContactEdits.check(wish) ?: return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        book.checkPermission()
        val peer = peerTag(request.session.peerStaticKey)
        val card = book.card(wish.lookupKey) ?: return run { request.error(ProtoError.Code.NOT_FOUND) }
        val plan = EditPlan.of(card, wanted)
        when {
            plan.isEmpty || edits.knows(peer, wish.clientId) -> answer(request, wish.lookupKey)
            !card.editable -> request.error(ProtoError.Code.INVALID_ARGUMENT)
            card.version != wish.version -> request.error(ProtoError.Code.CONFLICT)
            !allowed(peer) -> request.error(ProtoError.Code.BUSY)
            else -> {
                val key = book.edit(wish.lookupKey, plan)
                edits.add(peer, wish.clientId)
                answer(request, key)
            }
        }
    }

    private fun answer(request: LinkRequest, lookupKey: String?) {
        if (lookupKey == null) request.error(ProtoError.Code.NOT_FOUND)
        else request.reply(Envelope.newBuilder().setContactSaved(ContactSaved.newBuilder().setLookupKey(lookupKey)))
    }

    private fun create(wish: Wish, contact: NewContact, repeated: Boolean): String? {
        if (!repeated) remember(wish)
        val entry = (if (repeated) book.find(wish.mark, contact) else null) ?: book.create(contact)
        remember(Wish(wish.peer, wish.id, wish.mark, entry))
        return book.lookupKey(entry)
    }

    /** A repeat finds its own numbers there, so it needs no memory. */
    private fun add(lookupKey: String, numbers: List<NewNumber>): String? {
        val there = book.numbers(lookupKey) ?: return null
        val known = there.flatMapTo(HashSet()) { forms(it.number, it.e164) }
        val missing = numbers.filter { n -> forms(n.number, "").none { it in known }.also { if (it) known += forms(n.number, "") } }
        return if (missing.isEmpty()) lookupKey else book.add(lookupKey, missing)
    }

    private fun forms(number: String, e164: String): List<String> =
        listOf(number.filterNot(Char::isWhitespace), ContactNumbers.normalize(number, e164, book::e164)).filter(String::isNotEmpty)

    private fun allowed(peer: String): Boolean {
        val mine = times.getOrPut(peer) { ArrayDeque() }
        val now = clock.nowMs()
        while (mine.isNotEmpty() && now - mine.first() >= DAY_MS) mine.removeFirst()
        if (mine.size >= PER_DAY || mine.count { now - it < MINUTE_MS } >= PER_MINUTE) return false
        mine.addLast(now)
        return true
    }

    /** The phone was paired again, or unpaired. */
    fun forget(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        times.remove(peer)
        edits?.forget(peer)
        val all = wishes()
        if (all.keys.removeAll { it.first == peer }) write(all)
    }

    // ------------------------------------------------------------ memory

    private fun wishes(): LinkedHashMap<Pair<String, String>, Wish> = loaded ?: LinkedHashMap<Pair<String, String>, Wish>().also { all ->
        for (line in file.read().orEmpty()) {
            val words = line.split(' ')
            val mark = words.getOrNull(2)?.toLongOrNull() ?: continue
            val entry = words.getOrNull(3)?.toLongOrNull() ?: continue
            all[words[0] to words[1]] = Wish(words[0], words[1], mark, entry)
        }
        loaded = all
    }

    private fun remember(wish: Wish) {
        val all = LinkedHashMap(wishes())
        all.remove(wish.peer to wish.id)
        all[wish.peer to wish.id] = wish
        val mine = all.keys.filter { it.first == wish.peer }
        mine.take(maxOf(0, mine.size - remembered)).forEach(all::remove)
        write(all)
    }

    private fun write(all: LinkedHashMap<Pair<String, String>, Wish>) {
        file.write(all.values.map { "${it.peer} ${it.id} ${it.mark} ${it.entry}" })
        loaded = all // only what is on disk
    }

    companion object {
        const val MAX_REMEMBERED = 500
        const val PER_MINUTE = 20
        const val PER_DAY = 500
        private const val MINUTE_MS = 60_000L
        private const val DAY_MS = 24 * 60 * MINUTE_MS
        private const val MAX_KEY = 1_024
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** Null: a rule of `sync.md` is broken. */
        fun check(save: SaveContact): NewContact? {
            if (!ID.matches(save.clientId) || save.lookupKey.length > MAX_KEY) return null
            val name = save.displayName.trim()
            if (save.lookupKey.isEmpty() && (name.isEmpty() || name.length > ContactSync.MAX_NAME || !plain(name))) return null
            if (save.numbersCount !in 1..ContactSync.MAX_NUMBERS) return null
            val numbers = save.numbersList.map { n ->
                val number = n.number.trim()
                val label = n.label.trim()
                if (number.length > ContactSync.MAX_TEXT || label.length > ContactSync.MAX_TEXT || !plain(number) || !plain(label)) return null
                if (ContactMatch.asciiDigits(number).none { it in '0'..'9' }) return null
                val kind = if (label.isEmpty()) NewNumber.Kind.MOBILE else NewNumber.Kind.entries.firstOrNull { it.name.equals(label, ignoreCase = true) }
                NewNumber(number, kind, if (kind == null) label else "")
            }
            return NewContact(name, numbers.distinctBy { it.number })
        }

        private fun plain(text: String) = text.none(Char::isISOControl)
    }
}
