package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Records

/**
 * Monotonic time in milliseconds. Two of them are used, which differ on a phone whose CPU sleeps:
 * `SystemClock.elapsedRealtime()` runs on, `SystemClock.uptimeMillis()` (like `nanoTime` and every executor) stands still.
 */
fun interface LinkClock {
    fun nowMs(): Long
}

/** The limits table of `transport.md`. Change values only in tests. */
class LinkLimits(
    /** Largest message before the handshake is complete. */
    val maxPreAuthMessage: Int = 1024,
    /** Largest message afterwards on streams. */
    val maxMessage: Int = Records.MAX_SIZE,
    /** Largest message afterwards on GATT: a larger one could take longer than [ackTimeoutMs]. */
    val maxGattMessage: Int = 64 * 1024,
    /** The handshake must complete within this time of connecting. */
    val handshakeTimeoutMs: Long = 10_000,
    /** Unauthenticated connections kept open over all transports together. */
    val maxUnauthenticated: Int = 3,
    /** TCP: send a Ping on a control session when one direction was quiet for this long (awake time). */
    val pingIntervalMs: Long = 15_000,
    /** TCP: close when no valid record arrived on the control channel for this long (awake time). */
    val idleTimeoutMs: Long = 45_000,
    /** GATT: end the session when something we sent needs an Ack and has none after this long (awake time). */
    val ackTimeoutMs: Long = 20_000,
    /** How long the connection that carries our Unpair stays open for the peer to read it (local policy, not in the spec). */
    val unpairGraceMs: Long = 2_000,
    /** Received envelopes of one connection that may wait for the listener (local policy, not in the spec). */
    val maxQueuedEvents: Int = 256,
) {
    init {
        require(maxPreAuthMessage in 165..maxGattMessage && maxGattMessage <= maxMessage && maxMessage <= Records.MAX_SIZE)
        require(handshakeTimeoutMs > 0 && maxUnauthenticated > 0 && maxQueuedEvents > 0)
        require(pingIntervalMs > 0 && idleTimeoutMs > 0 && ackTimeoutMs > 0 && unpairGraceMs > 0)
    }

    /** Largest message once the handshake is complete. */
    internal fun maxMessage(kind: TransportKind) = if (kind == TransportKind.GATT) maxGattMessage else maxMessage
}

/** The peer broke a rule of `transport.md`; the connection must be closed. [reason] is for local logs and tests only. */
class LinkException(val reason: Reason) : Exception("link rule violated: $reason") {
    enum class Reason {
        /** A message or declared length is 0. */
        EMPTY_MESSAGE,
        /** A message or declared length exceeds the limit in force. */
        MESSAGE_TOO_LARGE,
        /** The first byte of a stream is neither 0x43 nor 0x41. */
        BAD_PREFACE,
        /** The stream ended inside a frame. */
        TRUNCATED,
        /** A fragment is shorter than its header. */
        FRAGMENT_TOO_SHORT,
        /** A fragment carries no payload. */
        FRAGMENT_EMPTY,
        /** The fragment sequence number is not the next one. */
        FRAGMENT_BAD_SEQ,
        /** FIRST while a message is incomplete. */
        FRAGMENT_UNEXPECTED_FIRST,
        /** A continuation without FIRST. */
        FRAGMENT_MISSING_FIRST,
        /** More bytes than the declared total. */
        FRAGMENT_OVERRUN,
        /** LAST before the total is complete. */
        FRAGMENT_EARLY_LAST,
        /** The total is complete but LAST is missing. */
        FRAGMENT_MISSING_LAST,
        /** A violation already happened on this connection. */
        CLOSED,
    }
}
