package dev.simbridge.server

/**
 * The app's watchdog, as a pure state machine: it decides when to wait for a running server to
 * attach, when to start one through adb, and how long to back off. Not thread-safe; the owner
 * runs [Effects] and feeds events on one thread. At most one timer is armed at a time.
 */
internal class Supervisor(private val effects: Effects, private val backoff: Backoff = Backoff(FIRST_MS, MAX_MS)) {
    /** WAITING: there is a reason not to try ([Block]); no timer runs. */
    enum class State { OFF, WAIT_ATTACH, STARTING, AWAIT_ATTACH, CONNECTED, BACKOFF, WAITING, STOPPING }

    interface Effects {
        /** Replaces the timer; [onTimer] when it fires. Null cancels. */
        fun timer(delayMs: Long?)

        /** Start the server through adb, then call [onLaunched] or [onLaunchFailed]; or [onBlocked], if it cannot be tried now. */
        fun launch(replace: Boolean)

        /** Ask the connected server to stop, then close the session. */
        fun stopServer()
        fun changed(state: State, detail: String)
    }

    enum class Launched { STARTED, ALREADY_RUNNING }

    var state = State.OFF
        private set
    private var replaceNext = false
    private var alreadyRunning = false
    private var stable = false
    private var helpless = 0

    /** Whether an attaching server may get a connection now. */
    val acceptsAttach get() = state in setOf(State.WAIT_ATTACH, State.STARTING, State.AWAIT_ATTACH, State.BACKOFF, State.WAITING, State.STOPPING)

    /** The user wants the server. It may be running already, so first give it time to attach. */
    fun enable() {
        if (state != State.OFF && state != State.STOPPING) return
        backoff.reset()
        helpless = 0
        replaceNext = false
        go(State.WAIT_ATTACH, GRACE_MS, "Looking for a running server…")
    }

    fun disable() {
        when (state) {
            State.OFF, State.STOPPING -> Unit
            State.CONNECTED -> {
                go(State.STOPPING, STOP_MS, "Stopping the server…")
                effects.stopServer()
            }
            else -> go(State.STOPPING, STOP_MS, "Waiting for the server, to stop it…")
        }
    }

    fun onConnected() {
        when (state) {
            State.STOPPING -> effects.stopServer()
            State.OFF, State.CONNECTED -> Unit
            else -> {
                replaceNext = false
                stable = false
                helpless = 0
                go(State.CONNECTED, STABLE_MS, "Connected to the server.")
            }
        }
    }

    fun onDisconnected() {
        when (state) {
            // The server may be alive (it attaches again by itself) or dead (started again after the grace time).
            // One that keeps dying soon after connecting is started less and less often.
            State.CONNECTED -> go(
                State.WAIT_ATTACH,
                if (stable) RECONNECT_MS else maxOf(GRACE_MS, backoff.next()),
                "Connection lost. Waiting for the server…",
            )
            else -> Unit
        }
    }

    /** The server confirmed STOP, or the attach call told it to stop. */
    fun onStopped() {
        if (state == State.STOPPING) go(State.OFF, null, "Stopped.")
    }

    fun onLaunched(result: Launched) {
        if (state != State.STARTING) return
        replaceNext = false
        alreadyRunning = result == Launched.ALREADY_RUNNING
        go(State.AWAIT_ATTACH, ATTACH_MS, if (alreadyRunning) "A server is already running. Waiting for it…" else "Started. Waiting for the server…")
    }

    /** [needsUser]: waiting is pointless until the user does something, so only retry slowly, and ever more so. */
    fun onLaunchFailed(message: String, needsUser: Boolean) {
        if (state != State.STARTING) return
        replaceNext = false
        val delay = if (needsUser) minOf(MAX_MS shl minOf(helpless++, 8), HELPLESS_MS) else backoff.next()
        go(State.BACKOFF, delay, "$message Next try in ${(delay + 999) / 1000} s.")
    }

    /** It cannot be started now, for a reason that will be reported again when it changes or ends ([onWay]). */
    fun onBlocked(says: String) {
        if (state == State.STARTING || state == State.WAITING) go(State.WAITING, null, says)
    }

    /** What was in the way is gone, or something changed that may help. */
    fun onWay() {
        when (state) {
            State.WAITING -> start()
            State.BACKOFF -> go(State.BACKOFF, FIRST_MS, "Something changed. Next try in 2 s.")
            else -> Unit
        }
    }

    /** What [State.STARTING] is at. */
    fun note(text: String) {
        if (state == State.STARTING) effects.changed(state, text)
    }

    private fun start() {
        go(State.STARTING, null, "Starting the server…")
        effects.launch(replaceNext)
    }

    fun onTimer() {
        when (state) {
            State.WAIT_ATTACH, State.BACKOFF -> start()
            State.AWAIT_ATTACH -> {
                // It holds the lock but does not attach: it hangs. Replace it on the next try.
                replaceNext = alreadyRunning
                val delay = backoff.next()
                go(State.BACKOFF, delay, "The server did not attach. Next try in ${(delay + 999) / 1000} s.")
            }
            State.CONNECTED -> {
                stable = true
                backoff.reset()
            }
            State.STOPPING -> go(State.OFF, null, "No server answered; it may still be running.")
            State.OFF, State.STARTING, State.WAITING -> Unit
        }
    }

    private fun go(next: State, timerMs: Long?, detail: String) {
        state = next
        effects.timer(timerMs)
        effects.changed(next, detail)
    }

    companion object {
        /** Longer than a running server takes to look for us ([dev.simbridge.shell.ServerMain]). */
        const val GRACE_MS = 4_000L

        /** After a good session a server that lives comes back at once, so one that does not is dead. */
        const val RECONNECT_MS = 1_500L
        const val ATTACH_MS = 20_000L
        const val STABLE_MS = 60_000L
        const val STOP_MS = 12_000L
        const val FIRST_MS = 2_000L
        const val MAX_MS = 300_000L
        const val HELPLESS_MS = 3_600_000L
    }
}
