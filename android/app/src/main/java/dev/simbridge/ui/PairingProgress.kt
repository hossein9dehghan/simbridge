package dev.simbridge.ui

import dev.simbridge.protocol.link.PairingSecrets

/** What the pairing screen shows. */
internal sealed interface PairingProgress {
    data object Preparing : PairingProgress
    data class Showing(val secondsLeft: Int) : PairingProgress
    data object Paired : PairingProgress
    data object Expired : PairingProgress
    data object TooManyFailures : PairingProgress

    /** Cancelled, or the link was turned off. */
    data object Cancelled : PairingProgress

    /** The code could not be made. */
    data object Failed : PairingProgress

    val isOver: Boolean get() = this !is Preparing && this !is Showing
    val canTryAgain: Boolean get() = isOver && this !is Paired

    companion object {
        /**
         * [openedAtMs] on the same monotonic clock as [nowMs], taken before the secret was made, so that the screen never
         * shows a code for longer than it is valid; null while it is being made.
         */
        fun of(openedAtMs: Long?, nowMs: Long, ended: PairingSecrets.Ended?): PairingProgress = when {
            openedAtMs == null -> Preparing
            ended == PairingSecrets.Ended.USED -> Paired
            ended == PairingSecrets.Ended.EXPIRED -> Expired
            ended == PairingSecrets.Ended.TOO_MANY_FAILURES -> TooManyFailures
            ended != null -> Cancelled
            else -> {
                val left = openedAtMs + PairingSecrets.LIFETIME_MS - nowMs
                if (left <= 0) Expired else Showing(((left + 999) / 1000).toInt())
            }
        }
    }
}
