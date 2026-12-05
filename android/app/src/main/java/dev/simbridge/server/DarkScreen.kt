package dev.simbridge.server

/**
 * Keeps this phone's display dark in a call that the iPhone has, as with a headset: what was dark before the call goes dark again when something of the call
 * turns it on. Decides only; [Screen] does.
 *
 * - A call is taken up only if the display was off at the iPhone's wish, or before the call rang that it answers. A call that the iPhone does not take, or
 *   whose sound does not run, is not touched; an emergency call is never taken (CallCenter), and the helper looks itself.
 * - The call's own changes (the wish, dialling, the answer, active, its end) each allow one sleep within [WINDOW_MS], [SETTLE_MS] after the display is on.
 * - Two calls of the iPhone are one: a swap, or a second one that it answers, changes nothing. A call that rings meanwhile and is not answered there ends it.
 * - Whoever turns it on at another time, or unlocks, has it: nothing more is done in this call. A display that comes on again in the
 *   same moment stays on until it goes off by itself. Touches and keys are not known here: no app may see them.
 *
 * Any thread. No Android classes here.
 */
internal class DarkScreen(
    private val screen: Screen,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    interface Screen {
        /** Somebody could use it now. */
        val on: Boolean

        /** Another app has a call, or nobody here could turn the display off. */
        val busy: Boolean

        /** Must not block. */
        fun sleep()
    }

    /** A call that the iPhone takes, with a display that was dark before it. */
    private class Taken {
        /** Until when each of its changes may still be answered. */
        val allowed = ArrayDeque<Long>()
        var changedMs = 0L
        var activeMs = 0L
        var sound = false
        var ended = false
    }

    private var taken: Taken? = null

    /** The display is on because of [taken], or of its ringing. */
    private var ours = false

    /** Since when the display is on, as far as it was told; null: off. Before we looked: ever. */
    private var onSinceMs: Long? = null

    /** A call rings; whether the display was off before that. */
    private var rang: Boolean? = null

    /** From now on the changes of the display are told. */
    @Synchronized
    fun begin() {
        forget()
        forget()
        onSinceMs = if (screen.on) Long.MIN_VALUE else null
    }

    /** Nobody here can turn it off any more, or nobody wants it. */
    @Synchronized
    fun forget() {
        taken = null
        rang = null
        ours = false
    }

    @Synchronized
    fun turnedOn() {
        val now = nowMs()
        if (onSinceMs == null) onSinceMs = now
        val call = taken ?: return
        if (now - call.changedMs >= WINDOW_MS) {
            taken = null
            ours = false
            return
        }
        // Once for each change: what comes on again may be the user.
        ours = call.allowed.any { now < it }
        if (ours) soon(call)
    }

    @Synchronized
    fun turnedOff() {
        onSinceMs = null
        ours = false
    }

    /** Somebody has this phone in the hand. */
    @Synchronized
    fun unlocked() {
        taken = null
        ours = false
        if (rang != null) rang = false
    }

    /** One more call rings here. */
    @Synchronized
    fun rings() {
        val first = rang == null
        val since = onSinceMs
        rang = first && (!screen.on || (ours && taken != null) || since == null || (since != Long.MIN_VALUE && nowMs() - since < RING_MS))
        // In a call of the iPhone too: the phone behaves as always, unless the iPhone takes this one as well.
        taken = null
        ours = false
    }

    /** None rings any more. */
    @Synchronized
    fun ringsNoMore() {
        rang = null
    }

    /** The iPhone dials, answers or fetches a call now. */
    @Synchronized
    fun take() {
        val answers = rang
        val dark = answers ?: (!screen.on || (ours && taken != null))
        taken = null
        ours = false
        if (!dark || screen.busy) return
        val call = Taken()
        taken = call
        ours = screen.on
        changed(call)
    }

    /** That call changed. */
    @Synchronized
    fun changed(active: Boolean) {
        val call = taken?.takeUnless { it.ended } ?: return
        if (active && call.activeMs == 0L) call.activeMs = nowMs()
        changed(call)
    }

    /** Its sound runs on the iPhone. */
    @Synchronized
    fun sound() {
        taken?.sound = true
    }

    /** It is not the iPhone's any more, but goes on. */
    @Synchronized
    fun over() {
        if (taken?.ended == true) return
        taken = null
        ours = false
    }

    @Synchronized
    fun ended() {
        val call = taken ?: return
        call.ended = true
        changed(call)
    }

    private fun changed(call: Taken) {
        val now = nowMs()
        // Without sound on the iPhone somebody talks here.
        if (!call.sound && call.activeMs != 0L && now - call.activeMs >= SOUND_MS) {
            taken = null
            return
        }
        call.changedMs = now
        call.allowed.addLast(now + WINDOW_MS)
        if (ours && screen.on) soon(call)
        if (call.ended) later(WINDOW_MS) { drop(call) }
    }

    @Synchronized
    private fun drop(call: Taken) {
        if (taken !== call) return
        taken = null
        ours = false
    }

    private fun soon(call: Taken) = later(SETTLE_MS) { look(call) }

    @Synchronized
    private fun look(call: Taken) {
        val now = nowMs()
        call.allowed.removeAll { it <= now }
        // Not answered yet: that it was is the next change.
        if (rang != null || taken !== call || !ours || !screen.on || screen.busy || call.allowed.isEmpty()) return
        call.allowed.removeFirst()
        screen.sleep()
    }

    companion object {
        /** So long after a change of the call the display is on because of it. */
        const val WINDOW_MS = 2_500L

        /** So long before Android tells us that a call rings the display may have come on for it. */
        const val RING_MS = 1_500L

        /** What turns it on should be done with that first. */
        const val SETTLE_MS = 200L

        /** From the moment in which the call was answered until its sound runs. */
        const val SOUND_MS = 8_000L
    }
}
