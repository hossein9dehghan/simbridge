package dev.simbridge.remote.text

import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTest {
    @Test
    fun codes() {
        for ((text, code) in listOf(
            "482913 is your Harbor Bank verification code. It expires in 10 minutes." to "482913",
            "Your code: 1234" to "1234",
            "G-482913 is your verification code." to "482913",
            "Use 123-456 to verify your account" to "123456",
            "Your OTP is 778 211. Do not share it." to "778211",
            "رمز پویا: ۴۸۲۹۱۳\nمبلغ: ۱٬۲۵۰٬۰۰۰ ریال\nاین رمز را به هیچ‌کس ندهید." to "482913",
            "بانک\nمبلغ:1,250,000\nرمز:90817263\nزمان:12:30:45" to "90817263",
            "کد تأیید شما ۱۲۳۴۵ است" to "12345",
            "كد تاييد: ٥٥٦٦٧٧" to "556677",
            "کدتان ۹۹۸۸ است. مبلغ ۲۵۰۰۰۰ تومان" to "9988",
            "مبلغ ۲۵۰۰۰۰ ریال کارت *۱۲۳۴ رمز ۶۵۴۳۲۱" to "654321",
            "Security code 4821 for card x9933, \$1200" to "4821",
            "@example.com #482913 is your code" to "482913",
        )) assertEquals(text, code, VerificationCode.find(text))
    }

    @Test
    fun noCodes() {
        for (text in listOf(
            "See you at 1930", "Call me on 09125550132", "Your statement 2026 is ready", "واریز ۲۵۰۰۰۰ ریال به کارت شما", "مانده: 1,250,000 ریال رمز خود را به کسی ندهید",
            "کد ملی ۰۰۱۲۳۴۵۶ ثبت شد", "Your promo code SAVE is valid until 12/11/2026", "Barcode 123456", "Order 12345678901 code", "کد رهگیری ۱۲۳۴۵۶۷", "Pay \$4821 with your password", "", "رمز",
            "code 1234 ".repeat(1000),
        )) assertNull(text, VerificationCode.find(text))
    }

    @Test
    fun search() {
        val text = "می‌رسم خانهٔ شما، کتابِ آبی"
        for (query in listOf("ميرسم", "می رسم", "می‌رسم", "كتاب", "خانه", "ابی", "")) assertTrue(query, SearchText.contains(text, query))
        assertFalse(SearchText.contains(text, "نیست"))
        assertTrue(SearchText.contains("شماره ۰۹۱۲۵۵۵۰۱۳۲", "0912555"))
        assertTrue(SearchText.contains("٠٩١٢", "۰۹۱۲"))
        assertTrue(SearchText.contains("Café ZOË", "cafe zoe"))
        assertFalse("a space matters in Latin", SearchText.contains("the red", "ther"))
    }

    @Test
    fun links() {
        fun found(text: String) = TextLink.find(text).map { it.kind to it.target }
        assertEquals(
            listOf(TextLink.Kind.NUMBER to "+98 912 555 0132", TextLink.Kind.WEB to "https://example.com/a?b=1", TextLink.Kind.MAIL to "a.b@example.org"),
            found("Call +98 912 555 0132, see https://example.com/a?b=1. Or a.b@example.org!"),
        )
        assertEquals(listOf(TextLink.Kind.WEB to "https://example.ir/x"), found("ببینید example.ir/x، خوب است"))
        assertEquals(listOf(TextLink.Kind.WEB to "https://www.example.com"), found("(www.example.com)"))
        val persian = "با ۰۹۱۲۵۵۵۰۱۳۲ تماس بگیرید"
        val link = TextLink.find(persian).single()
        assertEquals("09125550132", link.target)
        assertEquals("۰۹۱۲۵۵۵۰۱۳۲", persian.substring(link.start, link.end))
        assertEquals(listOf(TextLink.Kind.NUMBER to "(415) 555-0132"), found("at (415) 555-0132."))
        for (text in listOf("Your code: 12345678", "Order 12345678901234567890", "*780*1*09125550132#", "card 6037-9912-0000-1234", "version 1.2.3", "end.Start", "file.txt")) assertEquals(text, emptyList<Any>(), found(text))
        assertEquals("an address has no number in it", listOf(TextLink.Kind.WEB to "https://t.co/09125550132"), found("t.co/09125550132"))
    }

    @Test
    fun segments() {
        assertEquals(0, SmsLength.parts(""))
        assertEquals(1, SmsLength.parts("a".repeat(160)))
        assertEquals(2, SmsLength.parts("a".repeat(161)))
        assertEquals(3, SmsLength.parts("a".repeat(307)))
        assertEquals("a euro counts twice", 2, SmsLength.parts("a".repeat(159) + "€"))
        assertEquals("é is in the plain alphabet", 1, SmsLength.parts("é".repeat(160)))
        assertEquals(1, SmsLength.parts("س".repeat(70)))
        assertEquals(2, SmsLength.parts("س".repeat(71)))
        assertEquals(3, SmsLength.parts("س".repeat(135)))
    }

    @Test
    fun whatCannotBeDialled() {
        for (number in listOf("112", "۱۱۲", "911", "110", "115", "1 1 5")) assertEquals(number, DialProblem.Kind.EMERGENCY, DialProblem.of(number, "IR"))
        assertNull("another country's", DialProblem.of("115", "DE"))
        assertEquals(DialProblem.Kind.SERVICE_CODE, DialProblem.of("*100#", "IR"))
        assertEquals(DialProblem.Kind.SERVICE_CODE, DialProblem.of("*112#", "IR"))
        assertEquals(DialProblem.Kind.INVALID, DialProblem.of("MyBank", "IR"))
        assertEquals(DialProblem.Kind.INVALID, DialProblem.of("0912,1", "IR"))
        assertEquals(DialProblem.Kind.INVALID, DialProblem.of("+", "IR"))
        assertNull(DialProblem.of("+98 912 555 0132", "IR"))
    }

    @Test
    fun typedNumbers() {
        assertEquals("0912 555 0132", TypedNumber.grouped("09125550132"))
        assertEquals("415 5550", TypedNumber.grouped("4155550"))
        assertEquals("+98912", TypedNumber.grouped("+98912"))
        assertEquals("*100#", TypedNumber.grouped("*100#"))
        assertEquals("+989125550132", TypedNumber.accepted("+۹۸ (912) 555-0132"))
    }

    @Test
    fun contactsWhileDialling() {
        fun contact(key: String, name: String, vararg numbers: String) = Contact(key, name, numbers.map { ContactNumber(it) })
        val index = DialIndex(listOf(contact("z", "Zoë Adams", "+44 7700 900123"), contact("m", "مریم", "0912 555 0132"), contact("d", "Dan Wood", "0912 555 0199", "021 5550 0146")))
        fun names(typed: String) = index.matches(typed).map { it.contact.key }
        assertEquals(listOf("z"), names("963"))
        assertEquals("a word in the middle", listOf("z"), names("232"))
        assertEquals(listOf("m", "d"), names("0912"))
        assertEquals("without the zero", listOf("m", "d"), names("912555"))
        assertEquals(true, index.matches("+989125550132").single().complete)
        assertEquals("021 5550 0146", index.matches("0146").single().number.number)
        assertEquals(emptyList<String>(), names("*963#"))
        assertEquals(emptyList<String>(), names("9"))
    }

    @Test
    fun initials() {
        assertEquals("MC", Initials.of("Maya Chen"))
        assertEquals("Mo", Initials.of("Mom"))
        assertEquals("مر", Initials.of("مریم احمدی"))
        assertEquals("رض", Initials.of("دکتر رضایی"))
        assertEquals("", Initials.of("+44 7700"))
    }

    @Test
    fun directions() {
        assertEquals(Script.PERSIAN, Script.of("۱۲ سلام"))
        assertEquals(Script.LATIN, Script.of("12 hi سلام"))
        assertNull(Script.of("۱۲ 34"))
    }
}
