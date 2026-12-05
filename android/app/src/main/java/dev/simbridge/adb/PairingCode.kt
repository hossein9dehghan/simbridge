package dev.simbridge.adb

/** The 6-digit code shown by Settings › Wireless debugging › Pair device with pairing code. */
internal object PairingCode {
    const val LENGTH = 6

    /**
     * Returns the code as exactly 6 ASCII digits, or null. Surrounding whitespace is dropped and
     * Persian/Arabic digits are accepted, because that is what the user's keyboard may produce.
     */
    fun parse(input: CharSequence?): String? {
        val ascii = input?.trim()?.map { c ->
            when (c) {
                in '0'..'9' -> c
                in '۰'..'۹' -> '0' + (c - '۰')
                in '٠'..'٩' -> '0' + (c - '٠')
                else -> return null
            }
        } ?: return null
        return String(ascii.toCharArray()).takeIf(::isValid)
    }

    fun isValid(code: String) = code.length == LENGTH && code.all { it in '0'..'9' }
}
