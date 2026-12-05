package dev.simbridge.link.contacts

import dev.simbridge.link.store.base64Url
import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.protocol.v1.EditContact
import java.security.MessageDigest

/**
 * One number or e-mail as the phone has it. The same one may be there several times, once for each account. [kind]: Android's own number of it, and
 * the user's words for a custom one; [label] says it in words. Not a data class: `toString` must not print it.
 */
internal class CardEntry(val id: Long, val text: String, val label: String, val kind: String, val editable: Boolean)

/** What of a contact can be edited. */
internal class ContactCard(val name: String, val numbers: List<CardEntry>, val emails: List<CardEntry>, val editable: Boolean) {
    val version: String get() = version(name, numbers.map { it.text to it.kind }, emails.map { it.text to it.kind })

    companion object {
        /** Of what is shown, in any order, each once. Not of Android's own counters, which change without a reason. */
        fun version(name: String, numbers: List<Pair<String, String>>, emails: List<Pair<String, String>>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun put(text: String) = digest.update(text.toByteArray().let { "${it.size}:".toByteArray() + it })
            put(name)
            for (list in listOf(numbers, emails)) {
                val sorted = list.filter { it.first.isNotBlank() }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
                put("${sorted.size}")
                sorted.forEach { (text, kind) ->
                    put(text)
                    put(kind)
                }
            }
            return base64Url(digest.digest().copyOf(12))
        }
    }
}

/** How it should be. [id] 0: new. */
internal class WantedEntry(val id: Long, val text: String, val label: String)

internal class WantedCard(val name: String, val numbers: List<WantedEntry>, val emails: List<WantedEntry>)

/** Only the differences. Null in [Change]: stays as it is. */
internal class ListPlan(val changes: List<Change>, val adds: List<WantedEntry>, val deletes: List<Long>) {
    class Change(val id: Long, val text: String?, val label: String?)

    val isEmpty get() = changes.isEmpty() && adds.isEmpty() && deletes.isEmpty()

    companion object {
        /** What the user sees as one entry is changed and deleted in all accounts that let it be. */
        fun of(rows: List<CardEntry>, wanted: List<WantedEntry>): ListPlan {
            val shown = rows.filter { it.text.isNotBlank() }.groupBy { it.text.trim() to it.label }
            val used = HashSet<Pair<String, String>>()
            val changes = ArrayList<Change>()
            val adds = ArrayList<WantedEntry>()
            fun known(w: WantedEntry) = shown.entries.firstOrNull { (_, group) -> w.id != 0L && group.any { it.id == w.id } }?.key
            val taken = wanted.mapNotNullTo(HashSet(), ::known)
            // First those that are certain, so that a new one does not take their place.
            for (w in wanted.sortedBy { if (known(it) != null) 0 else 1 }) {
                val exact = w.text to w.label
                val key = known(w)?.takeIf { it !in used }
                    ?: exact.takeIf { it in shown && it !in taken && it !in used }
                    ?: shown.keys.firstOrNull { it.first == w.text && it !in taken && it !in used }
                if (key == null) {
                    if (used.add(exact)) adds += w
                    continue
                }
                used += key
                if (key == exact) continue
                for (row in shown.getValue(key).filter { it.editable }) {
                    changes += Change(row.id, w.text.takeIf { it != key.first }, w.label.takeIf { it != key.second })
                }
            }
            return ListPlan(changes, adds, shown.filterKeys { it !in used }.values.flatten().filter { it.editable }.map { it.id })
        }
    }
}

internal class EditPlan(val name: String?, val numbers: ListPlan, val emails: ListPlan) {
    val isEmpty get() = name == null && numbers.isEmpty && emails.isEmpty

    companion object {
        fun of(card: ContactCard, wanted: WantedCard) =
            EditPlan(wanted.name.takeIf { it != card.name.trim() }, ListPlan.of(card.numbers, wanted.numbers), ListPlan.of(card.emails, wanted.emails))
    }
}

internal object ContactEdits {
    const val MAX_EMAIL = 200
    const val MAX_EMAILS = 20
    private const val MAX_KEY = 1_024
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    /** Null: a rule of `sync.md` is broken. */
    fun check(edit: EditContact): WantedCard? {
        val name = edit.displayName.trim()
        if (!ID.matches(edit.clientId) || edit.lookupKey.length !in 1..MAX_KEY || edit.version.isEmpty()) return null
        if (name.length !in 1..ContactSync.MAX_NAME || !plain(name)) return null
        if (edit.numbersCount !in 1..ContactSync.MAX_NUMBERS || edit.emailsCount > MAX_EMAILS) return null
        val numbers = edit.numbersList.map { n ->
            val (number, label) = n.number.trim() to n.label.trim()
            if (number.length > ContactSync.MAX_TEXT || label.length > ContactSync.MAX_TEXT || !plain(number) || !plain(label) || n.id < 0) return null
            if (ContactMatch.asciiDigits(number).none { it in '0'..'9' }) return null
            WantedEntry(n.id, number, label)
        }
        val emails = edit.emailsList.map { e ->
            val (address, label) = e.address.trim() to e.label.trim()
            if (address.length > MAX_EMAIL || label.length > ContactSync.MAX_TEXT || !plain(label) || e.id < 0) return null
            if ('@' !in address || address.any { it.isWhitespace() || it.isISOControl() }) return null
            WantedEntry(e.id, address, label)
        }
        return WantedCard(name, numbers, emails)
    }

    private fun plain(text: String) = text.none(Char::isISOControl)
}
