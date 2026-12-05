package dev.simbridge.link.block

import dev.simbridge.protocol.v1.BlockRule
import dev.simbridge.protocol.v1.BlockRule.Kind

/** Which calls a list of rules is about (`blocking.md`). No Android types. */
internal object BlockRules {
    const val MAX_RULES = 500
    const val MAX_VALUE = 40

    /** 48 hours after an emergency call nothing is blocked: somebody may call back. */
    const val PAUSE_MS = 48 * 3_600_000L
    private const val COMPARED = 9
    private val ALWAYS_FREE = setOf("112", "911", "999", "000")

    /** Digits, with a leading +. `00` is the same as +. */
    fun plain(number: String): String {
        val text = number.trim()
        val digits = text.filter { it in '0'..'9' }
        return when {
            text.startsWith("+") -> "+$digits"
            digits.startsWith("00") && digits.length > 5 -> "+" + digits.drop(2)
            else -> digits
        }
    }

    fun valid(rule: BlockRule, isEmergency: (String) -> Boolean): Boolean {
        val value = rule.value
        if (value.length > MAX_VALUE || value.any { it.isISOControl() }) return false
        val plain = plain(value)
        val digits = plain.count { it in '0'..'9' }
        return when (rule.kind) {
            Kind.NUMBER -> digits >= 3 && numberLike(value) && plain !in ALWAYS_FREE && !isEmergency(plain)
            Kind.PREFIX -> digits >= 3 && numberLike(value) && ALWAYS_FREE.none { it.startsWith(plain) } && !isEmergency(plain)
            Kind.SENDER -> value.trim().length in 1..11 && value.any { !it.isDigit() && it != '+' }
            Kind.WITHHELD -> value.isEmpty()
            else -> false
        }
    }

    private fun numberLike(value: String) = value.all { it in '0'..'9' || it in "+ -()." }

    /** A call from [number]; [withheld]: the network does not tell it. */
    fun blocksCall(rules: List<BlockRule>, number: String, withheld: Boolean): Boolean = rules.any { it.calls && matches(it, number, withheld) }

    private fun matches(rule: BlockRule, number: String, withheld: Boolean): Boolean {
        if (rule.kind == Kind.WITHHELD) return withheld
        val caller = plain(number)
        if (caller.isEmpty()) return false
        val value = plain(rule.value)
        return when (rule.kind) {
            Kind.NUMBER -> caller == value || (tail(caller) != null && tail(caller) == tail(value))
            Kind.PREFIX -> caller.startsWith(value)
            else -> false
        }
    }

    private fun tail(plain: String) = plain.filter { it in '0'..'9' }.takeIf { it.length >= COMPARED }?.takeLast(COMPARED)
}
