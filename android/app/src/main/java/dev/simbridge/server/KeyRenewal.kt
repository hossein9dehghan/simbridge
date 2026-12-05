package dev.simbridge.server

import dev.simbridge.adb.AdbEndpoint

/**
 * Pairs our own key with this phone's Wireless debugging again, some days before Android forgets it, if the user switched that on. Everything that could
 * go wrong ends it until the next day; the warnings (`KeyWatch`) go on as before. Main thread; no Android classes.
 */
internal class KeyRenewal(private val world: World) {
    interface World {
        /** The user's switch. */
        var on: Boolean
        var lastTryMs: Long
        val wallMs: Long

        /** The helper is wanted, connected and knows how. */
        val ready: Boolean
        val inCall: Boolean

        /** 0: unknown. */
        val pairedAtMs: Long

        /** False: the user switched Android's limit off. */
        val expires: Boolean?
        val wirelessOn: Boolean
        val screenOn: Boolean

        /** The user pairs with a code at this moment. */
        val pairing: Boolean

        /** Runs [action] once, some time after the screen went off. */
        fun afterScreenOff(action: () -> Unit)
        fun phonesPaired(then: (Boolean?) -> Unit)

        /** Whether a pairing dialog of this phone is open. */
        fun dialogOpen(then: (Boolean) -> Unit)

        /** [then] gets a ticket, or the helper's word why not. */
        fun open(then: (RenewTicket?, why: String?) -> Unit)
        fun find(name: String, then: (AdbEndpoint?) -> Unit)
        fun pair(endpoint: AdbEndpoint, password: String, then: (Boolean) -> Unit)
        fun close(paired: Boolean, then: (Boolean) -> Unit)

        /** The try is over, whatever came of it. */
        fun over()
        fun renewed()
        fun failed()
        fun later(delayMs: Long, action: () -> Unit)
    }

    private var waiting = false

    /** Of the try that runs; 0: none. */
    private var running = 0
    private var rounds = 0
    private var opened = false

    private val due: Boolean
        get() {
            val now = world.wallMs
            val since = now - world.lastTryMs
            val age = now - world.pairedAtMs
            return world.on && world.ready && world.expires != false && (since >= DAY_MS || since < 0) &&
                (world.pairedAtMs <= 0 || age < 0 || age >= FROM_DAYS * DAY_MS)
        }

    private val possible get() = world.wirelessOn && !world.inCall && !world.pairing

    /** Now and then, when something may have changed. */
    fun look() {
        if (running != 0 || !due || !possible) return
        if (world.screenOn) {
            if (waiting) return
            waiting = true
            return world.afterScreenOff {
                waiting = false
                if (!world.screenOn) look()
            }
        }
        val mine = ++rounds
        running = mine
        world.phonesPaired { any ->
            when {
                running != mine -> Unit
                any == null -> rest() // not readable now
                !any -> {
                    world.on = false // nobody is there that it would be for
                    rest()
                }
                else -> world.dialogOpen { busy -> if (running == mine) { if (busy || world.screenOn || !possible) rest() else begin(mine) } }
            }
        }
    }

    private fun begin(mine: Int) {
        world.lastTryMs = world.wallMs
        world.open { ticket, why ->
            if (ticket == null) {
                if (running != mine) return@open
                rest()
                // The user, or Android, has taken the key away: it is not for us to bring it back.
                if (why == RenewEngine.UNKNOWN) world.on = false
                // The helper's own limit and the phone in the hand are no failures: the next look tries again.
                if (why == RenewEngine.IN_USE || why == RenewEngine.OFF) world.lastTryMs = 0 else if (why != RenewEngine.TOO_SOON) world.failed()
                return@open
            }
            if (running != mine) return@open world.close(false) {} // interrupted meanwhile
            opened = true
            world.later(LIMIT_MS) { if (running == mine) end(false) }
            world.find(ticket.name) { endpoint ->
                when {
                    running != mine -> Unit
                    endpoint == null -> end(false)
                    else -> world.pair(endpoint, ticket.password) { ok ->
                        // Our side ends a moment before Android's: closed at once, it would not count.
                        if (running == mine) world.later(if (ok) SETTLE_MS else 0) { if (running == mine) end(ok) }
                    }
                }
            }
        }
    }

    private fun rest() {
        running = 0
        opened = false
        world.over()
    }

    private fun end(paired: Boolean) {
        rest()
        world.close(paired) { closed -> if (paired && closed) world.renewed() else world.failed() }
    }

    /** Somebody took the phone into the hand, or a call begins: Android's one pairing is for them. Tried again another time. */
    fun interrupt() {
        if (running == 0) return
        val open = opened
        rest()
        if (!open) return
        world.lastTryMs = 0
        world.close(false) {}
    }

    companion object {
        const val DAY_MS = 24 * 3_600_000L

        /** Two tries before the first warning. */
        const val FROM_DAYS = 3
        const val LIMIT_MS = 20_000L
        const val SETTLE_MS = 3_000L
    }
}
