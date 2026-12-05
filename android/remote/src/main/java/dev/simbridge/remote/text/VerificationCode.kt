package dev.simbridge.remote.text

/**
 * A one-time code in an incoming text, in ASCII digits. Better none than a wrong one: an amount, a card, a phone number and a date are not codes, and
 * without a word that says so nothing is. The same as on the iPhone.
 */
object VerificationCode {
    private val WORDS = listOf(
        "code", "codes", "otp", "passcode", "password", "pin", "verification", "verify", "2fa", "token", "security",
        "کد", "رمز", "گذرواژه", "پویا", "تایید", "توکن",
        // The neighbours' languages, where the same texts come from.
        "رقم التحقق", "الرمز", "kod", "código", "codigo", "codice", "подтверждения", "код",
    ).map(SearchText::folded).distinct()

    /** After "code", these are something else. */
    private val OTHERS = listOf(
        "postal code", "zip code", "area code", "promo code", "discount code", "country code", "کد ملی", "کد پستی", "کد تخفیف", "کد اشتراک", "کد رهگیری", "کد پیگیری", "کد قرارداد", "کد مشتری",
    ).map(SearchText::folded)
    private val MONEY = listOf("ریال", "تومان", "تومن", "irr", "rial", "usd", "eur", "dollars", "euros", "$", "€", "£").map(SearchText::folded)

    /** Runs of 4 to 8 digits, or two groups of three or four ("123-456"), not part of something longer. */
    private val CANDIDATE = Regex("(?<![0-9+*])(?<![0-9][.,٬/:\\- ])(?:[0-9]{3,4}[\\- ][0-9]{3,4}|[0-9]{4,8})(?![0-9/:*])(?![.,٬\\-][0-9])(?! [0-9])")

    /** Longer texts are nobody's code. */
    private const val LONGEST = 4_000

    fun find(text: String): String? {
        if (text.length > LONGEST) return null
        var folded = SearchText.folded(text)
        for (other in OTHERS) folded = folded.replace(other, " ")
        val words = WORDS.flatMap { positions(it, folded) }
        if (words.isEmpty()) return null
        var best: Pair<Int, String>? = null
        for (match in CANDIDATE.findAll(folded)) {
            val after = folded.substring(match.range.last + 1).take(12).trimStart()
            val before = folded.substring(maxOf(0, match.range.first - 2), match.range.first).filterNot(Char::isWhitespace)
            if (MONEY.any { after.startsWith(it) || before.endsWith(it) }) continue
            // "x1234" or "**1234" are the end of a card.
            if (before.endsWith("x") || before.endsWith("*") || before.endsWith("•")) continue
            val start = match.range.first
            // "Your code: 1234" reads better than "1234 is your code", and both are common.
            val nearest = words.minOf { if (it.last < start) start - it.last - 1 else it.first - start + 8 }
            if (best == null || nearest < best.first) best = nearest to match.value.filter(Char::isDigit)
        }
        // Far from the word it is something else.
        return best?.takeIf { it.first <= 90 }?.second
    }

    /** Whole words only: "code" is not in "barcode". */
    private fun positions(word: String, text: String): List<IntRange> {
        val found = ArrayList<IntRange>()
        var from = text.indexOf(word)
        while (from >= 0) {
            val end = from + word.length
            val starts = from == 0 || !text[from - 1].isLetter()
            // Persian endings are written on: "کدتان", "رمزِ". Latin words end.
            val ends = end >= text.length || !text[end].isLetter() || word.any { it.code > 127 }
            if (starts && ends) found += from until end
            from = text.indexOf(word, end)
        }
        return found
    }
}
