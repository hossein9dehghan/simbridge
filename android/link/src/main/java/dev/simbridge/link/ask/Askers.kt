package dev.simbridge.link.ask

import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.v1.Envelope

/**
 * Sends a state to the iPhones that know it: on the active session, and only if it was asked for there. No Ack is expected.
 * At most one every [gapMs]; the last one is never left out. Use from one thread.
 */
internal class Askers<S : Any>(
    private val clock: LinkClock,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val gapMs: Long,
    private val state: () -> S?,
    private val envelope: (S) -> Envelope.Builder,
    /** What of it is worth a message of its own. */
    private val matters: (S) -> Any = { it },
) {
    private class Asked(var told: Any, var toldMs: Long, var waiting: Boolean = false)

    private val asked = HashMap<ControlSession, Asked>()
    private val active = HashMap<String, ControlSession>()

    /** It is being answered: it gets the state in the answer, not beside it. */
    fun onAsking(session: ControlSession) {
        asked.remove(session)
    }

    /** It was answered with [told]. */
    fun onAsked(session: ControlSession, told: S) {
        if (session.isOpen) asked[session] = Asked(matters(told), clock.nowMs())
    }

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    fun onClosed(session: ControlSession) {
        asked.remove(session)
        active.values.remove(session)
    }

    fun onChanged() {
        if (active.values.none { it in asked }) return
        val now = state() ?: return
        active.values.toList().forEach { tell(it, now) }
    }

    private fun tell(session: ControlSession, now: S) {
        val known = asked[session] ?: return
        if (known.waiting || matters(now) == known.told) return
        val wait = known.toldMs + gapMs - clock.nowMs()
        if (wait > 0) {
            known.waiting = true
            later(wait) {
                known.waiting = false
                if (asked[session] === known && session in active.values) state()?.let { tell(session, it) }
            }
            return
        }
        known.told = matters(now)
        known.toldMs = clock.nowMs()
        session.send(envelope(now))
    }
}

/** At most [most] in [periodMs], for each iPhone. */
internal class RateLimit(private val clock: LinkClock, private val most: Int, private val periodMs: Long) {
    private val times = HashMap<String, ArrayDeque<Long>>()

    fun take(peer: String): Boolean {
        val mine = times.getOrPut(peer) { ArrayDeque() }
        val now = clock.nowMs()
        while (mine.isNotEmpty() && now - mine.first() >= periodMs) mine.removeFirst()
        if (mine.size >= most) return false
        mine.addLast(now)
        return true
    }
}
