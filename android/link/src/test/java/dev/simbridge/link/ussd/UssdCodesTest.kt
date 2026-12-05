package dev.simbridge.link.ussd

import dev.simbridge.link.ussd.UssdCodes.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

class UssdCodesTest {
    private fun kinds(kind: Kind, vararg codes: String, emergency: (String) -> Boolean = { false }) =
        codes.forEach { assertEquals(it, kind, UssdCodes.kind(it, emergency)) }

    @Test
    fun `the carrier's codes`() = kinds(
        Kind.PLAIN, "*140#", "*140*11#", "*1#", "#123#", "*555*4*3*1#", "*100*#", "*780*1*09120000000#", "*#100#", "*140**1#", "*3#", "*021#",
        "*" + "1".repeat(98) + "#",
    )

    @Test
    fun `asking what a service is set to is free`() = kinds(Kind.PLAIN, "*#21#", "*#33#", "*#43#", "*#002#", "*#31#")

    @Test
    fun `codes that change forwarding, barring, waiting or who sees the number`() = kinds(
        Kind.CHANGES_SERVICE,
        "*21*+1#".replace("+", ""), "**21*09120000000#", "##21#", "#21#", "*21#", "**61*09120000000*11*20#", "**62*1#", "**67*1#", "##002#", "##004#", "**004*1#",
        "*33*0000#", "#33*0000#", "**330*1#", "*331#", "*332#", "*333#", "*35*1#", "*351#", "*353#", "*43#", "#43#", "*30#", "*31#", "#31#", "*76#", "*77#", "*300#", "*37#", "*66#", "*75#",
    )

    @Test
    fun `not codes, and codes that would also call a number`() = kinds(
        Kind.REFUSED, "", "*", "#", "##", "*#", "**#", "140", "*140", "140#", "1#", "*140#1", "*31#09120000000", "*21#*140#", "*140# ", " *140#", "*140,1#", "*140;#", "+140#",
        "*14a#", "*۱۴۰#", "*140#\n", "*#*#4636#*#*", "***140#", "###140#", "#*140#", "*140##", "*" + "1".repeat(99) + "#",
    )

    @Test
    fun `PIN, PUK and the barring password, in every form`() {
        for (code in listOf("03", "04", "042", "05", "052")) for (before in listOf("*", "**", "#", "##", "*#")) kinds(Kind.REFUSED, "$before$code#", "$before$code*1111*2222*2222#")
    }

    @Test
    fun `what phones keep for themselves`() = kinds(Kind.REFUSED, "*#06#", "*2767*3855#", "*2767*2878#", "#2767#")

    @Test
    fun `emergency numbers are never relayed`() {
        kinds(Kind.REFUSED, "*112#", "#112#", "**112#", "##112#", "*#112#", "*911#", "*999#", "*000#", "*112*#")
        kinds(Kind.REFUSED, "*115#", "*#115#") { it == "115" }
        kinds(Kind.REFUSED, "#911#", "*112#") { true }
        kinds(Kind.REFUSED, "*77#", "*47*#") { it.startsWith("*") } // a code that is an emergency number itself
        kinds(Kind.REFUSED, "*47#") { it == "*47#" }
        kinds(Kind.PLAIN, "*110*1#", "*115*4#", "*1120#") { it == "110" || it == "115" } // longer codes are the carrier's
    }
}
