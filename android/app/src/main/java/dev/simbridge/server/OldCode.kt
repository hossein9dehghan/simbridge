package dev.simbridge.server

/**
 * A helper of an older version of the app is connected. It works, but it should make room for this version, which it does by itself when its
 * session ends and there is no call ([Handover]); where that does not help it is replaced through adb. Main thread; no Android classes.
 */
internal class OldCode(private val world: World) {
    interface World {
        /** Any sound that has to do with a call, also ringing. */
        fun inCall(): Boolean

        /** A helper could be started through adb now. */
        val reachable: Boolean

        /** Ends the session; the helper lives on and looks for us again. */
        fun endSession()

        /** Starts this version in its place, but not during a call. */
        fun replace(then: (worked: Boolean) -> Unit)
        fun later(delayMs: Long, action: () -> Unit)
    }

    /** A session with a helper of another version. */
    var old = false
        private set
    private var asked = 0
    private var replacing = false
    private var waiting = false
    private var pauseMs = FIRST_MS

    /** A session began. [same]: null when the helper does not tell. */
    fun onSession(same: Boolean?) {
        old = same == false
        if (!old) {
            asked = 0
            pauseMs = FIRST_MS
        }
        if (old) soon(if (asked == 0) FIRST_MS else AGAIN_MS)
    }

    fun onEnd() {
        old = false
    }

    /** Wi-Fi or Wireless debugging changed. */
    fun onWay() {
        if (old) soon(FIRST_MS)
    }

    private fun soon(delayMs: Long) {
        if (waiting) return
        waiting = true
        world.later(delayMs) {
            waiting = false
            step()
        }
    }

    private fun step() {
        if (!old || replacing) return
        when {
            world.inCall() -> soon(CALL_MS)
            asked < ASKS -> {
                asked++
                old = false // until it is back
                world.endSession()
            }
            world.reachable -> {
                replacing = true
                world.replace { worked ->
                    replacing = false
                    if (!worked && old) {
                        soon(pauseMs)
                        pauseMs = minOf(pauseMs * 4, LAST_MS)
                    }
                }
            }
            else -> Unit // onWay
        }
    }

    companion object {
        const val FIRST_MS = 10_000L
        const val CALL_MS = 60_000L

        /** Longer than it rests between two tries ([Handover.GAP_MS]). */
        const val AGAIN_MS = 70_000L
        const val LAST_MS = 3_600_000L

        /** It makes room at the first one if it can; the second is for one that was busy. */
        const val ASKS = 2
    }
}
