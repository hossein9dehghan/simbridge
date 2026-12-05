package dev.simbridge.shell

/** Release builds have no probes; the debug source set has the real one. */
internal object ProbeTools {
    fun early(@Suppress("UNUSED_PARAMETER") mode: String, @Suppress("UNUSED_PARAMETER") args: Array<String>) = Unit

    fun run(@Suppress("UNUSED_PARAMETER") mode: String, @Suppress("UNUSED_PARAMETER") args: Array<String>) = Unit
}
