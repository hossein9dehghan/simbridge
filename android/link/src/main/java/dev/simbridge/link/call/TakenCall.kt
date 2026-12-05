package dev.simbridge.link.call

import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.State

/**
 * The calls that an iPhone takes, from its wish on: this phone is silent for them before the sound runs (`audio.md`). Tells the port what becomes of them.
 * Two calls are one thing for the port: it hears of an end only when none of them talks any more. Never an emergency call, and no call that was answered
 * on this phone. Not thread-safe: use from one thread. Free of Android types.
 */
internal class TakenCall(
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val port: () -> CallAudioPort?,
) {
    private class Taken(val peer: String, var callId: String, val clientId: String) {
        var state = State.STATE_UNSPECIFIED

        /** On hold the phone's sound is another call's. */
        var away = false
    }

    private val calls = ArrayList<Taken>()

    /** The one that was asked for last, and what it was before. */
    private var asked: Taken? = null
    private var before: Taken? = null

    /** The port was told that one is taken, and not that it is over. */
    private var on = false
    private var connected = emptySet<String>()
    private var carried: String? = null
    private val ringing = HashSet<String>()

    /** It is answered, moved or taken back ([callId]) or dialled ([clientId], it has no id yet) next. */
    fun taking(peer: String, callId: String, clientId: String) {
        val known = calls.firstOrNull { callId.isNotEmpty() && it.callId == callId }
        if (known != null) calls -= known
        val fresh = Taken(peer, callId, clientId)
        calls += fresh
        asked = fresh
        before = known
        // Back from hold while another one talks: for the port it goes on.
        if (known == null || !on) {
            on = true
            port()?.take()
        }
        later(UNKNOWN_MS) { if (fresh in calls && fresh.callId.isEmpty()) gone(fresh) }
    }

    /** Android did not let it begin. */
    fun failed() {
        val it = asked?.takeIf { it in calls } ?: return
        calls -= it
        before?.let(calls::add)
        if (on && !talks()) over()
    }

    fun onCall(call: CallState) {
        if (call.state == State.RINGING) {
            if (ringing.add(call.callId)) port()?.rings()
        } else if (ringing.remove(call.callId) && ringing.isEmpty()) {
            port()?.ringsNoMore()
        }
        calls.firstOrNull { it.callId.isEmpty() && it.clientId.isNotEmpty() && call.clientCallId == it.clientId }?.callId = call.callId
        val it = calls.firstOrNull { it.callId.isNotEmpty() && it.callId == call.callId } ?: return
        if (call.state == State.ENDED) return ended(it)
        if (call.onPhone) return gone(it)
        if (call.state == it.state || call.state == State.RINGING) return
        it.state = call.state
        it.away = call.state == State.HOLDING
        when {
            !it.away && !on -> {
                on = true
                port()?.take()
                port()?.changed(call.state == State.ACTIVE)
            }
            !it.away -> port()?.changed(call.state == State.ACTIVE)
            on && calls.size == 1 -> over()
            on -> {
                if (talks()) port()?.changed(calls.any { c -> c.state == State.ACTIVE })
                awaitOther()
            }
        }
    }

    private fun talks() = calls.any { !it.away }

    private fun ended(call: Taken) {
        calls -= call
        if (!on) return
        if (calls.isEmpty()) {
            port()?.ended()
            return over()
        }
        port()?.changed(calls.any { it.state == State.ACTIVE })
        awaitOther()
    }

    /** It is not the iPhone's any more, but goes on. */
    private fun gone(call: Taken) {
        val talked = !call.away
        calls -= call
        // Whoever talks there now is heard at once.
        if (on && (talked || calls.isEmpty())) over()
    }

    /** Between two calls nobody talks for a moment, and Android may take the other one back. */
    private fun awaitOther() {
        if (!talks()) later(SWAP_MS) { if (on && !talks()) over() }
    }

    /** The peers with an open session. */
    fun onSessions(now: Set<String>) {
        connected = now
        for (it in calls.filter { it.peer !in now }) {
            later(LOST_MS) { if (it in calls && it.peer !in connected && carried != it.callId) lost(it) }
        }
    }

    private fun lost(call: Taken) {
        calls -= call
        if (on && !talks()) over()
    }

    /** The call whose sound an iPhone has. */
    fun onCarried(callId: String?) {
        val before = carried
        carried = callId
        if (callId == null && calls.any { it.callId == before && it.peer !in connected }) onSessions(connected)
    }

    private fun over() {
        on = false
        port()?.over()
    }

    companion object {
        /** Without a session of its iPhone, and without sound. */
        const val LOST_MS = 10_000L

        /** A call that was asked for and never seen. */
        const val UNKNOWN_MS = 20_000L

        /** From one call to the other. */
        const val SWAP_MS = 5_000L
    }
}
