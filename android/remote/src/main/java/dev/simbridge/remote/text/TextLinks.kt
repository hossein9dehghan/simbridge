package dev.simbridge.remote.text

import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.remote.store.Addresses

/** What can be touched in a text. [target]: as it is dialled or opened. Nothing happens before the user's touch. */
data class TextLink(val start: Int, val end: Int, val kind: Kind, val target: String) {
    enum class Kind { NUMBER, WEB, MAIL }

    companion object {
        private const val MOST = 20

        /** Longer texts are nobody's message. */
        private const val LONGEST = 20_000
        private val WEB = Regex(
            "(?i)(?<![\\p{L}\\p{N}@._/-])(?:https?://[^\\s<>\"«»]+|www\\.[^\\s<>\"«»]+|" +
                "(?:[a-z0-9-]+\\.)+(?:com|org|net|info|app|dev|io|me|ir|uk|de|fr|eu|co|us|ca|tv|link|shop)(?:/[^\\s<>\"«»]*)?(?![\\p{L}\\p{N}@-]))",
        )
        private val MAIL = Regex("(?<![\\p{L}\\p{N}._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")

        /** International, or with the zero of a national number; and as they are written in North America. */
        private val NUMBER = Regex(
            "(?<![\\p{L}\\p{N}+*#./:@_=&-])(?:(?:\\+|00|0)[1-9](?:[ \\-.()]{0,2}[0-9]){6,14}|\\(?[2-9][0-9]{2}\\)?[ .-][0-9]{3}[ .-][0-9]{4})(?![0-9*#@])",
        )

        /** In the order of the text. A one-time code, a card and an account are no numbers to call. */
        fun find(text: String): List<TextLink> {
            if (text.length > LONGEST) return emptyList()
            // The same length: each digit is one unit in all of these scripts.
            val ascii = ContactMatch.asciiDigits(text)
            val found = ArrayList<TextLink>()
            fun add(link: TextLink) {
                if (found.none { it.start < link.end && link.start < it.end }) found += link
            }
            MAIL.findAll(ascii).forEach { add(TextLink(it.range.first, it.range.last + 1, Kind.MAIL, it.value)) }
            WEB.findAll(ascii).forEach {
                val address = it.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '،', '؛', '؟', '\'')
                add(TextLink(it.range.first, it.range.first + address.length, Kind.WEB, if ("://" in address) address else "https://$address"))
            }
            val code = VerificationCode.find(text)
            NUMBER.findAll(ascii).filter { isNumber(ascii, it.range, code) }.forEach { add(TextLink(it.range.first, it.range.last + 1, Kind.NUMBER, Addresses.cleaned(it.value))) }
            return found.sortedBy { it.start }.take(MOST)
        }

        private fun isNumber(text: String, range: IntRange, code: String?): Boolean {
            val digits = Addresses.digits(text.substring(range))
            if (digits.length !in 7..15 || digits == code) return false
            // A part of something longer: a service code, a link, an account.
            val before = text.getOrNull(range.first - 1)
            val after = text.getOrNull(range.last + 1)
            if (before != null && (before.isDigit() || before in "*#+/=_@")) return false
            return after == null || !(after.isDigit() || after in "*#@_/")
        }
    }
}

/** How many SMS a text takes. The SIM phone divides it; this is for the user to see before. */
object SmsLength {
    /** The SIM phone refuses longer texts. */
    const val MAXIMUM = 1600

    private const val GSM = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private const val EXTENDED = "^{}\\[~]|€"

    fun parts(text: String): Int {
        if (text.isEmpty()) return 0
        val plain = text.all { it in GSM || it in EXTENDED }
        val count = if (plain) text.length + text.count { it in EXTENDED } else text.length
        val (single, split) = if (plain) 160 to 153 else 70 to 67
        return if (count <= single) 1 else (count + split - 1) / split
    }
}
