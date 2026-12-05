package dev.simbridge.remote.view

import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.ScheduledText
import dev.simbridge.remote.sync.SimChoices
import dev.simbridge.remote.text.SearchText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What a conversation shows, from the oldest to the newest. */
sealed interface ConversationItem {
    val key: String

    data class Day(val dateMs: Long, override val key: String) : ConversationItem

    /** The conversation moved to the other SIM. */
    data class Sim(val subscription: Int, override val key: String) : ConversationItem

    /** In a group, above what somebody else wrote. */
    data class Sender(val address: String, override val key: String) : ConversationItem

    /** [joins]: directly below the one before. */
    data class Bubble(val message: Message, val joins: Boolean, val showsStatus: Boolean) : ConversationItem {
        override val key get() = "m${message.id}"
    }

    data class Later(val text: ScheduledText) : ConversationItem {
        override val key get() = "s${text.id}"
    }

    companion object {
        private const val SECTION_MS = 45 * 60_000L
        private const val JOIN_MS = 120_000L

        fun of(messages: List<Message>, scheduled: List<ScheduledText>, zone: ZoneId = ZoneId.systemDefault()): List<ConversationItem> {
            val items = ArrayList<ConversationItem>()
            val lastOutgoing = messages.lastOrNull { it.outgoing }?.id
            var before: Message? = null
            for (m in messages) {
                val previous = before
                val starts = previous == null || m.dateMs - previous.dateMs > SECTION_MS || day(m.dateMs, zone) != day(previous.dateMs, zone)
                if (starts) items += Day(m.dateMs, "d${m.id}")
                if (previous != null && previous.subscription != m.subscription && previous.subscription > 0 && m.subscription > 0) items += Sim(m.subscription, "i${m.id}")
                val sender = m.mms?.sender.orEmpty().takeUnless { m.outgoing }.orEmpty()
                val sameSender = previous != null && previous.outgoing == m.outgoing && previous.mms?.sender.orEmpty() == sender
                if (sender.isNotEmpty() && (starts || !sameSender)) items += Sender(sender, "w${m.id}")
                val stated = m.outgoing && (m.status == MessageStatus.SENDING || m.status == MessageStatus.FAILED || m.id == lastOutgoing)
                // A state stands between them.
                val apart = (items.lastOrNull() as? Bubble)?.showsStatus != false
                items += Bubble(m, joins = !starts && !apart && sameSender && m.dateMs - previous.dateMs < JOIN_MS, showsStatus = stated)
                before = m
            }
            scheduled.forEach { items += Later(it) }
            return items
        }
    }
}

private fun day(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

/** How far back something is, as a list says it. */
enum class When {
    TODAY, YESTERDAY, WEEK, OLDER;

    companion object {
        fun of(ms: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): When {
            val days = day(nowMs, zone).toEpochDay() - day(ms, zone).toEpochDay()
            return when {
                days <= 0 -> TODAY
                days == 1L -> YESTERDAY
                days < 7 -> WEEK
                else -> OLDER
            }
        }
    }
}

/** Calls of the list that belong together: one after the other, with the same person, the same kind, on one day. */
data class CallGroup(val calls: List<CallRow>) {
    val newest get() = calls.first()
    val id get() = newest.id
    val ids get() = calls.map { it.id }

    companion object {
        fun of(calls: List<CallRow>, zone: ZoneId = ZoneId.systemDefault()): List<CallGroup> {
            val groups = ArrayList<MutableList<CallRow>>()
            for (call in calls) {
                val last = groups.lastOrNull()?.first()
                val same = last != null && (last.kind == CallKind.MISSED) == (call.kind == CallKind.MISSED) && day(last.dateMs, zone) == day(call.dateMs, zone) &&
                    (if (last.address.isEmpty() || call.address.isEmpty()) last.address == call.address else Addresses.same(last.address, call.address))
                if (same) groups.last() += call else groups += mutableListOf(call)
            }
            return groups.map(::CallGroup)
        }

        /** [missedOnly], and what the user looks for: a name, or digits. */
        fun filter(calls: List<CallRow>, missedOnly: Boolean, query: String, directory: Directory): List<CallRow> {
            val search = SearchText.Query(query.trim())
            val digits = Addresses.digits(query)
            return calls.filter { call ->
                if (missedOnly && call.kind != CallKind.MISSED) return@filter false
                if (query.isBlank()) return@filter true
                search.isIn(directory.of(call.address)?.name ?: call.address) || (digits.length >= 2 && digits in Addresses.digits(call.address))
            }
        }
    }
}

/** One of the search's answers: a conversation by its name or number, or a message in it. */
data class Found(val conversation: Conversation, val message: Message? = null)

object MessageSearch {
    /** Conversations first by whom they are with, then by what is in them, each once. [find]: the store's search. */
    fun run(query: String, conversations: List<Conversation>, directory: Directory, find: (String, (String, String) -> Boolean) -> List<Message>): List<Found> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        val search = SearchText.Query(text)
        val digits = Addresses.digits(text).takeIf { it.length >= 3 && text.none(Char::isLetter) }
        val people = conversations.filter { c ->
            (listOf(c.address) + c.members).any { a -> a.isNotEmpty() && (search.isIn(directory.of(a)?.name ?: a) || digits != null && digits in Addresses.digits(a)) }
        }
        val byId = conversations.associateBy { it.id }
        val named = people.map { it.id }.toSet()
        val texts = find(text) { whole, _ -> search.isIn(whole) }.distinctBy { it.thread }.filter { it.thread !in named }.mapNotNull { m -> byId[m.thread]?.let { Found(it, m) } }
        return people.map { Found(it) } + texts
    }
}

/** The contacts under their letters. [letter] "#" is everything without one. */
data class ContactSection(val letter: String, val contacts: List<Contact>) {
    companion object {
        fun of(contacts: List<Contact>, query: String, compare: Comparator<String>): List<ContactSection> {
            val found = filter(contacts, query).sortedWith(Comparator { a, b -> compare.compare(a.name, b.name) })
            return found.groupBy { letter(it.name) }.map { (letter, list) -> ContactSection(letter, list) }.sortedWith { a, b ->
                if ((a.letter == OTHER) != (b.letter == OTHER)) (if (a.letter == OTHER) 1 else -1) else compare.compare(a.letter, b.letter)
            }
        }

        fun filter(contacts: List<Contact>, query: String): List<Contact> {
            if (query.isBlank()) return contacts
            val search = SearchText.Query(query.trim())
            val digits = Addresses.digits(query)
            return contacts.filter { c ->
                search.isIn(c.name) || c.emails.any { search.isIn(it.address) } || (digits.length >= 2 && query.none(Char::isLetter) && c.numbers.any { digits.trimStart('0') in Addresses.digits(it.number) })
            }
        }

        private fun letter(name: String): String {
            val first = name.trim().firstOrNull()?.takeIf(Char::isLetter) ?: return OTHER
            return SearchText.folded(first.toString()).take(1).uppercase().ifEmpty { OTHER }
        }

        const val OTHER = "#"
    }
}

/** Which SIM something goes out from: chosen now, then the wish for this person, then the SIM of the conversation, then the phone's own choice. Only one that is in the phone. */
object SimRule {
    fun choose(info: PhoneSnapshot, chosen: Int?, choices: Map<String, Int>, address: String, last: Int, fallback: Int): Int {
        val there = info.sims.map { it.subscription }.toSet()
        return listOfNotNull(chosen, SimChoices.of(choices, address), last.takeIf { it > 0 }, fallback.takeIf { it > 0 }).firstOrNull { it in there } ?: info.sims.firstOrNull()?.subscription ?: maxOf(0, fallback)
    }
}

/** What is put aside because its sender is blocked. A rule for many numbers hides no conversation in which the user has written. */
object Aside {
    fun split(conversations: List<Conversation>, rules: List<Rule>, hasOutgoing: (Long) -> Boolean): Pair<List<Conversation>, List<Conversation>> {
        if (rules.none { it.messages }) return conversations to emptyList()
        val (aside, shown) = conversations.partition { c ->
            val rule = if (c.address.isEmpty()) null else Rule.text(c.address, rules)
            rule != null && (rule.kind != Rule.Kind.PREFIX || !hasOutgoing(c.id))
        }
        return shown to aside
    }
}
