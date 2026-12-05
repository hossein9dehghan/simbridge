package dev.simbridge.server

/**
 * Says on this phone that calls have no sound on the iPhone, when that is so and only its user can change it. Main thread; no Android classes.
 */
internal class SoundGone(
    private val show: (Why) -> Unit,
    private val hide: () -> Unit,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
) {
    enum class Why { NO_WIFI, DEVELOPER_OFF, WIRELESS_OFF, OTHER_WIFI, NOT_PAIRED }

    private var why: Why? = null
    private var shown: Why? = null
    private var round = 0

    fun on(state: Supervisor.State, block: Block?, forgotten: Boolean) {
        val now = why(state, block, forgotten)
        if (now == null && state != Supervisor.State.CONNECTED && state != Supervisor.State.OFF) return // it is being tried: not over yet
        if (now == why) return
        why = now
        val mine = ++round
        when {
            now == null -> {
                if (shown != null) hide()
                shown = null
            }
            shown != null -> tell(now) // another reason, on the notification that is there
            else -> later(PATIENCE_MS) { if (mine == round) tell(now) }
        }
    }

    /** It matters now: a call rings, or the hotspot has just taken Wi-Fi away. Also again, if the user has put it away. */
    fun now() {
        val reason = why ?: return
        shown = null
        tell(reason)
    }

    private fun tell(reason: Why) {
        if (shown == reason) return
        shown = reason
        show(reason)
    }

    private fun why(state: Supervisor.State, block: Block?, forgotten: Boolean): Why? = when (state) {
        Supervisor.State.BACKOFF -> if (forgotten) Why.NOT_PAIRED else null
        Supervisor.State.WAITING -> if (forgotten) Why.NOT_PAIRED else when (block) {
            Block.NO_WIFI -> Why.NO_WIFI
            Block.DEVELOPER_OFF -> Why.DEVELOPER_OFF
            Block.OFF, Block.SWITCHED_OFF -> Why.WIRELESS_OFF
            Block.OTHER_WIFI, Block.NOT_HERE -> Why.OTHER_WIFI
            null -> null
        }
        else -> null
    }

    companion object {
        /** Wi-Fi comes and goes, and most of that nobody needs to know. */
        const val PATIENCE_MS = 60_000L
    }
}
