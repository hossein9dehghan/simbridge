package dev.simbridge.remote.text

import java.text.Normalizer

/**
 * Text as it is compared in a search. Arabic keyboards write ي and ك, Persian ones ی and ک; marks, tatweel and half spaces are often left out; digits
 * come in three kinds. The same as on the iPhone.
 */
object SearchText {
    private val MARKS = Regex("\\p{Mn}+")

    fun folded(text: String): String {
        val result = StringBuilder(text.length)
        for (c in Normalizer.normalize(text, Normalizer.Form.NFKD)) when (c) {
            'ي', 'ى' -> result.append('ی')
            'ك' -> result.append('ک')
            'ٱ' -> result.append('ا')
            'ة', 'ە', 'ہ' -> result.append('ه')
            // Tatweel, and what controls direction.
            'ـ', '‍', '‎', '‏', in '⁦'..'⁩', in '‪'..'‮' -> Unit
            // Half space.
            '‌' -> result.append(' ')
            in '۰'..'۹' -> result.append('0' + (c - '۰'))
            in '٠'..'٩' -> result.append('0' + (c - '٠'))
            else -> result.append(c)
        }
        return result.replace(MARKS, "").lowercase()
    }

    fun contains(text: String, query: String): Boolean = Query(query).isIn(text)

    /** "میرود" finds "می‌رود" and "می رود". */
    class Query(query: String) {
        private val folded = folded(query)

        /** Without spaces; null where a space matters. */
        private val joined = folded.filterNot(Char::isWhitespace).takeIf { it.length > 2 && Script.of(it) == Script.PERSIAN }

        fun isIn(text: String): Boolean {
            if (folded.isEmpty()) return true
            val whole = folded(text)
            return folded in whole || joined != null && joined in whole.filterNot(Char::isWhitespace)
        }
    }
}

/** Of the first letter that has one: which way a paragraph goes. */
enum class Script {
    LATIN, PERSIAN;

    companion object {
        fun of(text: String): Script? {
            for (c in text) when (c) {
                in '۰'..'۹', in '٠'..'٩' -> Unit
                in '؀'..'ۿ', in 'ݐ'..'ݿ', in 'ࢠ'..'ࣿ', in 'ﭐ'..'﷿', in 'ﹰ'..'﻾' -> return PERSIAN
                in 'A'..'Z', in 'a'..'z', in 'À'..'ɏ', in 'Ͱ'..'Ͽ', in 'Ѐ'..'ӿ' -> return LATIN
                else -> Unit
            }
            return null
        }
    }
}

/** Right-to-left text around numbers. */
object Bidi {
    /** So that a right-to-left paragraph cannot reorder it ("+98 912" must not become "912 98+"). */
    fun ltr(text: String) = LRI + text + PDI

    /** Text of unknown direction: it cannot reorder what is around it. */
    fun isolated(text: String) = FSI + text + PDI

    // As characters: in a string literal they would hide what the source says.
    private val LRI = Char(0x2066).toString()
    private val FSI = Char(0x2068).toString()
    private val PDI = Char(0x2069).toString()

    fun persianDigits(text: String): String = buildString { for (c in text) append(if (c in '0'..'9') '۰' + (c - '0') else c) }
}

/** Letters in front of a name: "Maya Chen" is MC, "Mom" is Mo, "مریم" is مر. Titles do not count. */
object Initials {
    private val TITLES = setOf("dr", "dr.", "mr", "mr.", "mrs", "mrs.", "ms", "ms.", "prof", "prof.", "دکتر", "مهندس", "آقای", "خانم", "استاد")

    fun of(name: String): String {
        var words = name.split(Regex("\\s+")).filter { it.isNotEmpty() && it.first().isLetter() }
        if (words.size > 1 && words.first().lowercase() in TITLES) words = words.drop(1)
        val first = words.firstOrNull() ?: return ""
        if (Script.of(name) == Script.PERSIAN) return first.filter(Char::isLetter).take(2)
        if (words.size == 1) return first.take(1).uppercase() + first.drop(1).take(1).lowercase()
        return (first.take(1) + words.last().take(1)).uppercase()
    }
}
