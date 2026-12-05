package dev.simbridge.protocol.link

import java.security.SecureRandom

/**
 * Lifecycle of the one-time pairing secret: 5 minutes, one successful pairing, at most 5 failures.
 * Lives in memory only. Thread-safe.
 *
 * Expiry is enforced on the monotonic [clock]; [wallClockMs] only fills in the QR's `e` field.
 */
class PairingSecrets(
    private val clock: LinkClock,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    /** A freshly opened secret, for the QR. */
    class Offer internal constructor(val secret: ByteArray, val expiresAtUnixSeconds: Long)

    /** The secret as used by one handshake. [id] ties the outcome to this secret and to no later one. */
    internal class Attempt(val id: Long, val secret: ByteArray)

    /** Why pairing is not open. */
    enum class Ended { NEVER_OPENED, USED, EXPIRED, TOO_MANY_FAILURES, CLOSED }

    private var id = 0L
    private var secret: ByteArray? = null
    private var deadlineMs = 0L
    private var failures = 0
    private var ended = Ended.NEVER_OPENED

    /** Creates a new secret; any earlier one stops working. */
    @Synchronized
    fun open(): Offer {
        burn(Ended.CLOSED)
        id++
        failures = 0
        deadlineMs = clock.nowMs() + LIFETIME_MS
        val fresh = ByteArray(SECRET_SIZE).also(random::nextBytes)
        secret = fresh
        return Offer(fresh.copyOf(), Math.floorDiv(wallClockMs(), 1000L) + LIFETIME_MS / 1000)
    }

    /** Discards the secret, for example when the QR screen is left. */
    @Synchronized
    fun close() = burn(Ended.CLOSED)

    /** Null while pairing is open, otherwise why it is not. */
    @Synchronized
    fun endedBecause(): Ended? = if (live() != null) null else ended

    @Synchronized
    internal fun attempt(): Attempt? = live()?.let { Attempt(id, it.copyOf()) }

    /** Records a failed pair-mode handshake that began with the secret [attemptId]. */
    @Synchronized
    internal fun recordFailure(attemptId: Long) {
        if (attemptId != id || live() == null) return
        if (++failures >= MAX_FAILURES) burn(Ended.TOO_MANY_FAILURES)
    }

    /** Uses the secret up. False if it was used, burned, expired or replaced since the handshake began. */
    @Synchronized
    internal fun consume(attemptId: Long): Boolean {
        if (attemptId != id || live() == null) return false
        burn(Ended.USED)
        return true
    }

    private fun live(): ByteArray? {
        if (secret != null && clock.nowMs() >= deadlineMs) burn(Ended.EXPIRED)
        return secret
    }

    private fun burn(reason: Ended) {
        val s = secret ?: return
        s.fill(0)
        secret = null
        ended = reason
    }

    companion object {
        const val SECRET_SIZE = 16
        const val LIFETIME_MS = 5 * 60_000L
        const val MAX_FAILURES = 5
    }
}
