package dev.simbridge.link.contacts

import dev.simbridge.protocol.link.ContactMatch
import org.junit.Assert.assertEquals
import org.junit.Test

class ContactNumbersTest {
    /** As Android would in Iran: national numbers begin with 0. */
    private fun iran(number: String): String? {
        val digits = number.filter { it in '0'..'9' }
        return when {
            digits.length == 11 && digits.startsWith("0") -> "+98" + digits.drop(1)
            digits.startsWith("0098") -> "+" + digits.drop(2)
            else -> null
        }
    }

    private fun normal(number: String, saved: String = "") = ContactNumbers.normalize(number, saved, ::iran)

    @Test
    fun `what Android's contacts say wins, if it is E164`() {
        assertEquals("+989121234567", normal("0912 123 4567", "+989121234567"))
        assertEquals("+4912345678", normal("0912 123 4567", "+4912345678"))
        for (bad in listOf("", "09121234567", "+0123456", "+98 912", "+12", "+1234567890123456")) assertEquals("+989121234567", normal("09121234567", bad))
    }

    @Test
    fun `international and national numbers, in any writing`() {
        for (n in listOf("0912 123 4567", "0912-123-4567", "(0912) 1234567", "۰۹۱۲ ۱۲۳ ۴۵۶۷", "٠٩١٢١٢٣٤٥٦٧", "+98 912 123 4567", "＋989121234567", "+۹۸۹۱۲۱۲۳۴۵۶۷", "0098 912 1234567")) {
            assertEquals(n, "+989121234567", normal(n))
        }
        assertEquals("the pause and the tones after it are not the number", "+989121234567", normal("09121234567,,123#"))
        assertEquals("+989121234567", normal("09121234567;5"))
    }

    @Test
    fun `a number without a country is its digits`() {
        assertEquals("110", normal("110"))
        assertEquals("110", normal("۱۱۰"))
        assertEquals("88881234", normal("8888-1234"))
        assertEquals("30001234", normal("3000 1234"))
        assertEquals("09121234567", ContactNumbers.normalize("0912 123 4567", "") { null })
        assertEquals("Android's answer must be E164 too", "09121234567", ContactNumbers.normalize("0912 123 4567", "") { "0912 123 4567" })
    }

    @Test
    fun `letters are keys when there are digits, and words are not numbers`() {
        assertEquals("18003569377", normal("1-800-FLOWERS"))
        assertEquals("18003569377", normal("1-800-flowers"))
        assertEquals("abcdefghijklmnopqrstuvwxyz".length, "22233344455566677778889999".length)
        assertEquals("122233344455566677778889999", normal("1abcdefghijklmnopqrstuvwxyz"))
        for (word in listOf("", " ", "Irancell", "همراه اول", "+", "--", ",,,")) assertEquals(word, "", normal(word))
    }

    @Test
    fun `codes and internet addresses have no normal form`() {
        for (n in listOf("*140#", "#31#09121234567", "09121234567*1", "user@example.com", "0912@example.com", "+", "+0912", "+12")) assertEquals(n, "", normal(n))
    }

    @Test
    fun `the caller's number finds the contact`() {
        val saved = listOf("a" to "0912 123 4567", "b" to "021 8888 1234", "c" to "110", "d" to "1-800-FLOWERS", "e" to "*140#")
        val numbers = saved.map { (key, n) -> ContactMatch.Number(key, normal(n)) }
        fun who(address: String) = ContactMatch.find(address, numbers)
        assertEquals("a", who("+989121234567"))
        assertEquals("a", who("09121234567"))
        assertEquals("a", who("9121234567"))
        assertEquals("a", who("00989121234567"))
        assertEquals("b", who("02188881234"))
        assertEquals("c", who("110"))
        assertEquals(null, who("0110"))
        assertEquals("d", who("18003569377"))
        assertEquals(null, who("Flowers"))
        assertEquals(null, who("140"))
        assertEquals(null, who(""))
    }
}
