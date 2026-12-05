package dev.simbridge.server

/** The mobile networks that one SIM may use by the user's choice, as Android's bits. [supported]: what this phone has, and the carrier lets it use. */
internal data class SimNetwork(val subscription: Int, val allowed: Long, val supported: Long)

/** [value] is ControlItem's: the newest generation that is allowed, 0 = another choice. [options]: the newest first. */
internal data class NetworkMode(val value: Int, val options: List<Int>)

/**
 * Between generations and Android's bits (TelephonyManager.NETWORK_TYPE_BITMASK_*). A choice is a newest generation, and everything older
 * stays allowed. CDMA, TD-SCDMA and Wi-Fi calling are left as they are. No Android classes.
 */
internal object NetworkModes {
    private fun bits(vararg types: Int): Long = types.fold(0L) { all, type -> all or (1L shl (type - 1)) }

    private val BITS = mapOf(
        5 to bits(20), // NR
        4 to bits(13, 19), // LTE, LTE_CA
        3 to bits(3, 8, 9, 10, 15), // UMTS, HSDPA, HSUPA, HSPA, HSPAP
        2 to bits(1, 2, 16), // GPRS, EDGE, GSM
    )

    private fun generations(of: Long): List<Int> = BITS.keys.filter { of and BITS.getValue(it) != 0L }

    /** Null: there is nothing to choose. */
    fun of(network: SimNetwork): NetworkMode? {
        val options = generations(network.supported)
        if (options.size < 2) return null
        val allowed = generations(network.allowed).filter { it in options }
        return NetworkMode(options.firstOrNull { mode -> options.filter { it <= mode } == allowed } ?: 0, options)
    }

    /** The bits for a choice. Null: it is none of the options. */
    fun allowed(mode: Int, network: SimNetwork): Long? {
        val options = of(network)?.options ?: return null
        if (mode !in options) return null
        val rest = network.allowed and BITS.values.reduce(Long::or).inv()
        return options.filter { it <= mode }.fold(rest) { all, generation -> all or BITS.getValue(generation) }
    }
}
