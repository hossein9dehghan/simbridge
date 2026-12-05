package dev.simbridge.protocol.link

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ContactMatchTest {
    private fun book(vararg entries: Pair<String, String>) = entries.map { ContactMatch.Number(it.first, it.second) }

    @Test
    fun `the exact number wins over an ending`() {
        val b = book("a" to "+989121234567", "b" to "+19121234567")
        assertEquals("b", ContactMatch.find("+19121234567", b))
        assertEquals("a", ContactMatch.find("+98 (912) 123-4567", b))
        assertNull(ContactMatch.find("09121234567", b), "two contacts end like that")
        assertNull(ContactMatch.find("+449121234567", b))
    }

    @Test
    fun `the last 9 digits, if they are one contact's`() {
        val b = book("a" to "+989121234567", "a" to "09121234567", "b" to "+982188881234")
        for (n in listOf("09121234567", "9121234567", "00989121234567", "0098 912 123 4567", "121234567", "۰۹۱۲۱۲۳۴۵۶۷")) assertEquals("a", ContactMatch.find(n, b), n)
        assertNull(ContactMatch.find("21234567", b), "8 digits")
        assertNull(ContactMatch.find("09131234567", b), "the ninth from the end")
    }

    @Test
    fun `fewer than 7 digits match exactly only`() {
        val b = book("police" to "110", "a" to "+989121234567", "six" to "234567", "seven" to "1234567")
        assertEquals("police", ContactMatch.find("110", b))
        assertNull(ContactMatch.find("+110", b))
        assertNull(ContactMatch.find("0110", b))
        assertEquals("six", ContactMatch.find("234567", b))
        assertNull(ContactMatch.find("+234567", b))
        assertEquals("seven", ContactMatch.find("+1234567", b))
        assertNull(ContactMatch.find("10", b))
    }

    @Test
    fun `several contacts with the very same number are always the same one`() {
        val b = book("z" to "+989121234567", "c" to "+989121234567", "x" to "110", "d" to "110")
        assertEquals("c", ContactMatch.find("+989121234567", b))
        assertEquals("d", ContactMatch.find("110", b.reversed()))
        assertNull(ContactMatch.find("09121234567", b))
    }

    @Test
    fun `words, codes and nothing are nobody`() {
        val b = book("empty" to "", "irancell" to "47226235", "a" to "+989121234567")
        for (n in listOf("", " ", "+", "Irancell", "IR 47226235", "بانک ۴۷۲۲۶۲۳۵", "-")) assertNull(ContactMatch.find(n, b), n)
        assertEquals("irancell", ContactMatch.find("47226235", b))
    }

    @Test
    fun `digits of other scripts`() {
        assertEquals("+98912", ContactMatch.asciiDigits("＋۹۸٩१۲"))
        assertEquals("a b/ک", ContactMatch.asciiDigits("a b/ک"))
    }
}
