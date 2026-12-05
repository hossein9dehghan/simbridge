package dev.simbridge.protocol.link

/**
 * Keeps the CPU running while work that must not be interrupted by sleep is under way. Implementations bound every hold
 * in time (`transport.md`: 30 s) and must be callable from any thread, also with locks held.
 */
fun interface KeepAwake {
    /** The work begins; it ends with [Hold.close]. */
    fun begin(): Hold

    /** [close] may be called any number of times, from any thread. */
    fun interface Hold : AutoCloseable {
        override fun close()
    }

    companion object {
        private val NOTHING = Hold {}

        /** For computers, which do not sleep. */
        val NONE = KeepAwake { NOTHING }
    }
}
