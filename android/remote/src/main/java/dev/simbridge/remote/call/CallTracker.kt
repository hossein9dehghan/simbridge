package dev.simbridge.remote.call

import dev.simbridge.protocol.v1.CallSnapshot
import dev.simbridge.protocol.v1.CallState

/**
 * Which CallStates and CallSnapshots count (`calls.md`). The phone sends CallStates on every open session, so they repeat and overtake each other; `sequence`
 * orders them. `session` identifies the session a message came on: one that opened later has a larger number. Pure.
 */
class CallTracker {
    class SnapshotResult(
        /** Calls that were live here and are not in the snapshot: they are over. */
        val ended: List<String>,
        /** To be applied, in the order of the snapshot. */
        val updated: List<CallState>,
    )

    private sealed interface End {
        data object Ended : End

        /** Not in the snapshot of this session. */
        data class Missing(val session: Long) : End
    }

    private class Entry(val sequence: Long, val end: End?)

    /** From oldest to newest. */
    private val calls = LinkedHashMap<String, Entry>()

    val live: Set<String> get() = calls.filterValues { it.end == null }.keys.toSet()

    /** True if the state is news and must be applied. */
    fun apply(state: CallState, session: Long): Boolean {
        if (state.callId.length !in 1..LONGEST_ID || state.state !in KNOWN) return false
        val entry = calls[state.callId]
        if (entry == null) {
            if (state.sequence <= 0) return false
            makeRoom()
        } else when (val end = entry.end) {
            null -> if (state.sequence <= entry.sequence) return false
            End.Ended -> return false
            // The call began while that snapshot was on its way, and another session was faster. What comes after the snapshot on the same session, or on a later
            // one, is newer than the snapshot. Anything else may be old.
            is End.Missing -> if (session < end.session || state.sequence < entry.sequence || state.state == CallState.State.ENDED) return false
        }
        calls[state.callId] = Entry(state.sequence, if (state.state == CallState.State.ENDED) End.Ended else null)
        return true
    }

    /** The first message of every control session. */
    fun apply(snapshot: CallSnapshot, session: Long): SnapshotResult {
        val listed = snapshot.callsList.map { it.callId }.toSet()
        val ended = live.filter { it !in listed }
        for (id in ended) calls[id] = Entry(calls.getValue(id).sequence, End.Missing(session))
        return SnapshotResult(ended, snapshot.callsList.filter { apply(it, session) })
    }

    /** The call was removed here without word from the phone (lost link). If it is still live later, it is news again. */
    fun forget(callId: String) {
        calls.remove(callId)
    }

    private fun makeRoom() {
        if (calls.size < MOST) return
        calls.remove(calls.entries.firstOrNull { it.value.end != null }?.key ?: calls.keys.first())
    }

    private companion object {
        const val MOST = 64
        const val LONGEST_ID = 64
        val KNOWN = setOf(CallState.State.RINGING, CallState.State.DIALING, CallState.State.ACTIVE, CallState.State.HOLDING, CallState.State.ENDED)
    }
}
