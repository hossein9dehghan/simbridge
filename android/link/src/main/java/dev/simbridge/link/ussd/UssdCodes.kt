package dev.simbridge.link.ussd

/** Which service codes may be relayed (`device.md`). */
internal object UssdCodes {
    enum class Kind {
        /** Not a code, or one that is never relayed. */
        REFUSED,

        /** Changes a service of the SIM: only with the user's explicit yes. */
        CHANGES_SERVICE,
        PLAIN,
    }

    private val CODE = Regex("""(\*\*|\*#|##|\*|#)([0-9]+)((?:\*[0-9]*)*)#""")

    /** Change or unblock the SIM's PINs or the barring password; wrong tries lock the SIM. */
    private val SECRETS = setOf("03", "04", "042", "05", "052")

    /** Supplementary services, 3GPP TS 22.030 annex B. */
    private val SERVICES = setOf(
        "002", "004", "21", "61", "62", "67",
        "33", "330", "331", "332", "333", "35", "351", "353",
        "43", "30", "31", "76", "77", "300", "37", "66", "75",
    )
    private val ALWAYS_EMERGENCY = setOf("112", "911", "999", "000")
    const val LONGEST = 100

    /** [emergency]: Android's answer, false if it has none. */
    fun kind(code: String, emergency: (String) -> Boolean): Kind {
        if (code.length > LONGEST) return Kind.REFUSED
        val (before, number, rest) = CODE.matchEntire(code)?.destructured ?: return Kind.REFUSED
        return when {
            rest.all { it == '*' } && (number in ALWAYS_EMERGENCY || emergency(number) || emergency(code) || emergency(code.removeSuffix("#"))) -> Kind.REFUSED
            number in SECRETS -> Kind.REFUSED
            before == "*#" && number == "06" -> Kind.REFUSED
            number == "2767" -> Kind.REFUSED
            number in SERVICES && before != "*#" -> Kind.CHANGES_SERVICE
            else -> Kind.PLAIN
        }
    }
}
