package dev.simbridge.link.contacts

import dev.simbridge.protocol.link.ContactMatch

/** The `normalized` form of a saved number: what the iPhone compares with the number of a caller (`sync.md`). */
internal object ContactNumbers {
    private val E164 = Regex("\\+[1-9][0-9]{3,14}")

    /**
     * E.164 if Android's contacts have it or [e164] can tell; otherwise the plain digits, so that a short code or a
     * number of an unknown country still matches itself. Empty for what is not a number (codes with `*` or `#`, SIP).
     */
    fun normalize(number: String, saved: String, e164: (String) -> String?): String {
        saved.takeIf(E164::matches)?.let { return it }
        val text = ContactMatch.asciiDigits(number).substringBefore(',').substringBefore(';').trim() // pauses: the rest are tones
        if ('@' in text || '*' in text || '#' in text || text.none { it in '0'..'9' }) return ""
        val plain = plain(text)
        if (plain.startsWith('+')) return plain.takeIf(E164::matches).orEmpty()
        // The text and not the digits: Android also knows extensions.
        return e164(text)?.takeIf(E164::matches) ?: plain
    }

    /** Letters as on a keypad: 1-800-FLOWERS. */
    private fun plain(text: String) = buildString {
        for (c in text) {
            when {
                c in '0'..'9' -> append(c)
                c == '+' && isEmpty() -> append(c)
                c.lowercaseChar() in 'a'..'z' -> append(KEYS[c.lowercaseChar() - 'a'])
            }
        }
    }

    //                          abcdefghijklmnopqrstuvwxyz
    private const val KEYS = "22233344455566677778889999"
}
