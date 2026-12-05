package dev.simbridge.server

import kotlin.random.Random

/** Exponential delays with jitter. */
internal class Backoff(
    private val firstMs: Long,
    private val maxMs: Long,
    private val random: Random = Random.Default,
) {
    var attempts = 0
        private set

    fun next(): Long {
        val base = (firstMs shl attempts.coerceAtMost(20)).coerceIn(firstMs, maxMs)
        attempts++
        return (base * random.nextDouble(0.8, 1.2)).toLong()
    }

    fun reset() {
        attempts = 0
    }
}
