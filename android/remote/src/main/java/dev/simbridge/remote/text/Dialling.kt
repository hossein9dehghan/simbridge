package dev.simbridge.remote.text

import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactNumber
import java.text.Normalizer

/** Numbers that must be dialled on a phone itself (calls.md). The SIM phone knows its network's numbers and refuses them too; this is the part that can be known here. */
object DialProblem {
    enum class Kind { EMERGENCY, SERVICE_CODE, INVALID }

    /** Null: it can be called. The SIM phone looks again. */
    fun of(number: String, region: String): Kind? {
        // Codes run in the network (call forwarding, balance); they are not calls. Commas would send tones.
        if (number.any { it in "*#" }) return Kind.SERVICE_CODE
        if (number.any { it in ",;" || it.isLetter() }) return Kind.INVALID
        if (Addresses.digits(number).length !in 1..20) return Kind.INVALID
        return if (isEmergency(number, region)) Kind.EMERGENCY else null
    }

    /** What GSM phones treat as an emergency call everywhere or without a SIM, except 118: a directory service in places. */
    private val EVERYWHERE = setOf("112", "911", "999", "000", "08", "110", "119")

    private val REGIONAL = mapOf(
        "IR" to "110 115 125", "GB" to "111", "NZ" to "111", "AU" to "106", "IN" to "100 101 102 108", "FR" to "15 17 18 114", "IT" to "113 115 118", "ES" to "061 091 062",
        "CH" to "117 118 144", "AT" to "122 133 144", "TR" to "155 156", "RU" to "101 102 103", "BR" to "190 192 193", "CN" to "120 122", "JP" to "118", "KR" to "113",
        "AE" to "998 997", "SA" to "997 998", "IQ" to "104 115 122", "AF" to "102 119", "PK" to "15 115 1122", "ZA" to "10111 10177", "MX" to "066", "AR" to "100 101 107",
    ).mapValues { it.value.split(' ').toSet() }

    fun isEmergency(number: String, region: String): Boolean {
        val text = Addresses.cleaned(number)
        if (text.any { it in "*#" }) return false
        val digits = Addresses.digits(text)
        return digits in EVERYWHERE || REGIONAL[region.uppercase()]?.contains(digits) == true
    }
}

/** Light grouping while typing; the SIM phone formats the real number. */
object TypedNumber {
    const val LONGEST = 40

    fun grouped(number: String): String {
        if (number.any { it in "*#," } || number.startsWith("+")) return number
        // Numbers with a trunk zero read as 0912 555 0132.
        val head = if (number.startsWith("0")) 4 else 3
        return when {
            number.length <= head -> number
            number.length <= head + 4 -> number.take(head) + " " + number.drop(head)
            else -> number.take(head) + " " + number.substring(head, head + 3) + " " + number.drop(head + 3)
        }
    }

    /** What may be typed or pasted, in ASCII digits. */
    fun accepted(text: String): String = ContactMatch.asciiDigits(text).filter { it in '0'..'9' || it in "+*#" }.take(LONGEST)
}

/** Finds contacts while a number is typed: by a part of their number, or by a name spelled with the letters on the keys. */
class DialIndex(contacts: List<Contact>) {
    /** [complete]: every digit is there. */
    data class Match(val contact: Contact, val number: ContactNumber, val complete: Boolean)

    private class Entry(val contact: Contact, val numbers: List<Pair<ContactNumber, String>>, val words: List<String>)

    private val entries = contacts.map { c ->
        Entry(c, c.numbers.map { it to Addresses.digits(it.number) }, c.name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.map(::keys))
    }

    /** Best first: the whole number, its beginning, a name, a part of the number. */
    fun matches(typed: String): List<Match> {
        if (typed.any { it in "*#,;" }) return emptyList()
        val digits = Addresses.digits(typed)
        if (digits.length < SHORTEST) return emptyList()
        // The trunk zero is not in an international number.
        val local = digits.trimStart('0')
        val isName = !typed.startsWith("+") && digits.none { it == '0' || it == '1' }
        val ranked = ArrayList<Pair<Int, Match>>()
        for (entry in entries) {
            var listed = false
            for ((number, plain) in entry.numbers) {
                val complete = Addresses.same(number.number, typed)
                val rank = when {
                    complete -> 0
                    plain.startsWith(digits) || plain.startsWith("0$digits") -> 1
                    local.length >= 3 && local in plain -> 3
                    else -> continue
                }
                listed = true
                ranked += rank to Match(entry.contact, number, complete)
            }
            val first = entry.numbers.firstOrNull()
            if (!listed && isName && first != null && entry.words.any { it.startsWith(digits) }) ranked += 2 to Match(entry.contact, first.first, false)
        }
        return ranked.sortedBy { it.first }.take(LIMIT).map { it.second }
    }

    companion object {
        private const val LIMIT = 50
        private const val SHORTEST = 2
        private val MARKS = Regex("\\p{Mn}+")
        private val LETTERS = listOf("abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz").flatMapIndexed { i, group -> group.map { it to '2' + i } }.toMap()

        /** "Zoë" is 963. Letters that are not on the keys end the word. */
        fun keys(word: String): String =
            Normalizer.normalize(word, Normalizer.Form.NFD).replace(MARKS, "").lowercase().map { LETTERS[it] ?: it.takeIf { c -> c in '0'..'9' } }.takeWhile { it != null }.joinToString("")
    }
}
