package dev.simbridge.protocol.link

/**
 * Whose name is shown for a number: the rule of `sync.md`, as the iPhone applies it. Android sends no names with calls or
 * messages; this is the reference that its contacts are tested against.
 */
object ContactMatch {
    /** One number of one contact. */
    class Number(val lookupKey: String, val normalized: String)

    private const val SHORTEST = 7
    private const val COMPARED = 9
    private val LETTERS = Regex("\\p{L}")

    /**
     * The contact of [address], or null: by the exact normalized number, otherwise by the last 9 digits if exactly one
     * contact has them. Numbers with fewer than 7 digits match exactly only. A sender that is a word is nobody's number.
     */
    fun find(address: String, numbers: Iterable<Number>): String? {
        if (LETTERS.containsMatchIn(address)) return null
        val wanted = plain(address)
        val digits = wanted.removePrefix("+")
        if (digits.isEmpty()) return null
        // Several contacts with the very same number: always the same one of them.
        numbers.filter { it.normalized == wanted }.minOfOrNull { it.lookupKey }?.let { return it }
        if (digits.length < SHORTEST) return null
        return numbers.filter { it.normalized.removePrefix("+").takeLast(COMPARED) == digits.takeLast(COMPARED) }
            .map { it.lookupKey }.distinct().singleOrNull()
    }

    private fun plain(address: String) = buildString {
        for (c in asciiDigits(address)) if (c in '0'..'9' || (c == '+' && isEmpty())) append(c)
    }

    /** With the digits of every script as 0 to 9, for example the Persian ۰۹۱۲, and the wide plus sign as +. */
    fun asciiDigits(text: String): String = buildString {
        for (c in text) append(if (c == '＋') '+' else if (c.isDigit()) c.digitToInt().digitToChar() else c)
    }
}
