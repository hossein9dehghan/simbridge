package dev.simbridge.link.call

/** Which numbers the iPhone may dial. */
internal object PhoneNumbers {
    private val NUMBER = Regex("\\+?[0-9]{1,20}")
    private val SEPARATORS = setOf(' ', '-', '(', ')', '.')

    /** Emergency everywhere, or on a phone without a usable SIM (3GPP TS 22.101); also without help from Android. */
    private val ALWAYS = setOf("112", "911", "999", "000")

    /**
     * The digits to dial, or null. Only plain numbers: `*` and `#` would run codes in the network (call forwarding, for
     * example) that are not calls, and `,` or `;` would send tones.
     */
    fun normalize(address: String): String? =
        if (address.length > 40) null else address.filterNot { it in SEPARATORS }.takeIf(NUMBER::matches)

    /** [system]: Android's answer; throws or returns null when it has none. */
    fun isEmergency(number: String, system: (String) -> Boolean?): Boolean {
        if (number in ALWAYS) return true
        val answer = try {
            system(number)
        } catch (_: RuntimeException) {
            null
        }
        return answer ?: (number.length <= 4) // cannot be ruled out
    }

    /** The same number, perhaps once with and once without the country code. */
    fun same(a: String, b: String): Boolean {
        val x = a.filter { it in '0'..'9' }.takeLast(COMPARED)
        val y = b.filter { it in '0'..'9' }.takeLast(COMPARED)
        return x.isNotEmpty() && x == y
    }

    private const val COMPARED = 7
}
