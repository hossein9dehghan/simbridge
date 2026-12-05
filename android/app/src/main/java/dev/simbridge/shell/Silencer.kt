package dev.simbridge.shell

import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.server.CallSilence
import java.io.IOException

/** The phone as [Silencer] sees it. */
internal interface SilencePhone {
    fun inCall(): Boolean

    /** Null: it cannot be read, so it must not be changed either. */
    fun read(setting: Setting): Int?

    /** True only if it reads back as [value]. */
    fun write(setting: Setting, value: Int): Boolean
    fun minVoiceVolume(): Int

    /** The volumes of calls on single devices that can be changed now, with the lowest value of each. The one in use first. */
    fun lowestVolumes(): Map<Setting, Int> = emptyMap()

    /** A call may come: what is slow the first time is done now. Changes nothing. */
    fun warm() = Unit

    /**
     * Makes a mute that is on take effect again: off for a moment, because writing what it already is does nothing. [between] runs in that moment, in which
     * volumes read as they are. [sure]: a longer moment, that no phone takes for nothing.
     */
    fun renew(setting: Setting, sure: Boolean = true, between: () -> Unit = {})

    /** Where the call is played, as any value that changes with it. */
    fun route(): Int

    /** What the phone's audio is in, as any value that changes with it. */
    fun mode(): Int = 0

    /** The volume that the call is played with now. */
    fun inUse(): Setting? = lowestVolumes().keys.firstOrNull()

    /** A call may be dialled or answered now, and what is silenced for it is nobody else's: no emergency call, no call of another app. */
    fun mayTake(): Boolean = false
}

/** [setting] was [original] and becomes [value]. */
internal data class Change(val setting: Setting, val original: Int, val value: Int)

/** The second process, which puts things back when this one dies. Every method throws IOException when it is gone. */
internal interface SilenceGuard {
    /** [value] null: it cannot be read again reliably, so it is put back whatever it reads. */
    fun keep(setting: Setting, original: Int, value: Int?)

    /** The same for several at once, which costs the time of one. */
    fun keepAll(all: List<Change>) = all.forEach { keep(it.setting, it.original, it.value) }
    fun clear(setting: Setting)
    fun here()
    fun finish(): Boolean
}

/**
 * Silences this phone while somebody holds it ([hold]) and a call goes on, or from the moment in which the iPhone takes a call ([take]), and puts everything back
 * after that. Whoever presses
 * Speaker, a volume key or Mute on the phone meanwhile does not end that: what was changed is silenced again at once. Only a
 * phone or an app that does not give in wins ([FIGHT]): then the rest goes back too, and nothing is silenced again until
 * the call is over.
 *
 * With the mute of the call's sound the volume of every device is held at its lowest too: a new route is played at that device's volume
 * for a moment whatever the mute says, and so is the moment in which the mute is made again ([SilencePhone.renew]). The volumes come first, the device in use before the
 * others, then the mutes: setting a volume ends the mute, so after the mute none is set any more, except in the moment of a renewal. At
 * the end volumes first, while it is still mute. What a phone refuses is remembered and not tried again.
 *
 * A phone may send the call's volume to its hardware again without telling anybody (the test phone: at 16:47:14 on 2026-11-24, without a change of the route), and forget the mute that it
 * still claims. So the mute is made again with every change of the call, of the audio mode and of the route, and after 0.3 and 1 s; every 2 s while the volume in use is at its lowest, where
 * that cannot be heard; and at once when the call's captured sound, which comes after that volume, is suddenly loud ([level]).
 *
 * Everything that touches the phone happens in [step], every [STEP_MS] on one thread. No Android classes here.
 */
internal class Silencer(
    private val methodsNow: () -> SilenceMethods,
    private val phone: SilencePhone,
    private val startGuard: () -> SilenceGuard,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    /** A line of times, debug builds only. */
    private val note: (String) -> Unit = {},
    /** False in tests, which call [step] themselves. */
    private val ownThread: Boolean = true,
    /** For a phone that nobody has tried: it may want something else in the middle of a call. */
    private val judge: SilenceJudge? = null,
) : CallSilence {
    private class Held(val original: Int, val value: Int)

    private val lock = Object()

    @Volatile
    private var methods = SilenceMethods.NONE
    private var owner: Any? = null
    private var preparedUntil = 0L
    private var heldMs = 0L

    /** A call that the iPhone takes, before and besides its sound. */
    private class Taken(val sinceMs: Long, var untilMs: Long) {
        var called = false
        var answered = false
    }

    private var taken: Taken? = null

    /** When the iPhone asked for what is silent now, as far as it is known. */
    private var askedMs = 0L

    /** The call changed. */
    private var news = false

    /** The sound is loud, and should not be. */
    private var resent = false

    /** What the silence is for was opened after it began. */
    private var openedLater = false
    private var thread: Thread? = null

    @Volatile
    override var state = PhoneSilence.NONE
        private set

    // Only in step().
    private val held = LinkedHashMap<Setting, Held>()

    /** Volumes that read as something else while the call is mute: they cannot be watched. */
    private val blind = HashSet<Setting>()

    /** Volumes that this phone does not take to their lowest, and what it took instead (null: nothing). */
    private val floors = HashMap<Setting, Int?>()
    private var active = false
    private var takenBack = false
    private var guard: SilenceGuard? = null
    private var guardFailures = 0
    private var toldWaiting = false
    private var retryMs = 0L
    private var idleSince = 0L
    private var hereMs = 0L
    private var route = 0
    private var mode = 0

    /** When the mutes are made again. */
    private val due = ArrayList<Long>()
    private var renewedMs = 0L
    private var renews = 0
    private var resends = 0
    private var wasInCall = false

    // Of the thread that captures.
    @Volatile
    private var listens = false

    @Volatile
    private var deafUntil = 0L
    private var loud = 0
    private var inVain = 0
    private var loudMs = 0L

    /** When something was changed that we had silenced. */
    private val changes = ArrayDeque<Long>()

    /** The phone did not take the last one that we wanted to undo: then every step counts. */
    private var refused = false

    /** A call may be carried soon: the second process takes a second to start. Must not block. */
    override fun prepare() = synchronized(lock) {
        if (this.owner == null && state == PhoneSilence.NONE) methods = methodsNow()
        if (!methods.known && judge == null) return
        preparedUntil = nowMs() + PREPARED_MS
        wake()
    }

    /** The sound of a call runs now, in both directions. Must not block. */
    override fun hold(owner: Any) = synchronized(lock) {
        if (this.owner == null && state == PhoneSilence.NONE) methods = methodsNow()
        if (!methods.known && judge == null) return
        this.owner = owner
        heldMs = nowMs()
        if (taken == null) askedMs = heldMs
        openedLater = false
        wake()
    }

    /** [agoMs]: since the iPhone asked. Silent from now on: a call is dialled or answered for it. Its sound follows, or this ends by itself. */
    override fun take(agoMs: Long) = synchronized(lock) {
        if (this.owner == null && state == PhoneSilence.NONE) methods = methodsNow()
        if (!methods.known) return
        val now = nowMs()
        if (state == PhoneSilence.NONE) askedMs = now - agoMs
        taken = Taken(now, now + DIAL_MS)
        preparedUntil = maxOf(preparedUntil, now + PREPARED_MS)
        wake()
    }

    override val judging get() = judge?.judging == true
    override fun said(db: Int) = judge?.said(db) ?: Unit
    override fun goes(toCall: Boolean) = judge?.goes(toCall) ?: Unit
    override fun broke(capture: Boolean) = judge?.broke(capture) ?: Unit

    /** Something is to be looked after, or to be tried. Must not block. */
    fun look() = synchronized(lock) { if (judge?.busy == true) wake() }

    override fun call(active: Boolean) = synchronized(lock) {
        judge?.news(active)
        taken?.let {
            if (active && !it.answered && owner == null) it.untilMs = nowMs() + SOUND_MS
            if (active) it.answered = true
        }
        news = true
        lock.notifyAll()
    }

    /** It is not the iPhone's, or nobody could be heard. Sound that runs is not touched by this. */
    override fun drop() = synchronized(lock) {
        taken = null
        lock.notifyAll()
    }

    /** The loudest of 20 ms of what the call sounds like here, in dBFS. Any thread, but one. */
    override fun level(db: Int) {
        judge?.heard(db)
        if (!listens) return
        val now = nowMs()
        if (now < deafUntil || db < LOUD_DB) {
            loud = 0
            return
        }
        if (++loud < LOUD_FRAMES) return
        loud = 0
        deafUntil = now + DEAF_MS
        // A phone whose capture is not behind its volume is always loud: not a sign of anything.
        inVain = if (now - loudMs < IN_VAIN_MS) inVain + 1 else 0
        loudMs = now
        if (inVain >= IN_VAIN) {
            listens = false
            return
        }
        synchronized(lock) {
            resent = true
            lock.notifyAll()
        }
    }

    override fun opened(owner: Any) = synchronized(lock) {
        if (this.owner !== owner) return
        openedLater = true
        lock.notifyAll()
    }

    private fun wake() {
        if (ownThread && thread == null) {
            thread = Thread(::loop, "audio-silence").apply {
                isDaemon = true
                start()
            }
        }
        lock.notifyAll()
    }

    /** It ended. A later [hold] by somebody else counts. */
    override fun release(owner: Any) = synchronized(lock) {
        if (this.owner === owner) {
            this.owner = null
            // On another connection it begins again in a moment.
            taken?.let { it.untilMs = nowMs() + GAP_MS }
        }
        lock.notifyAll()
    }

    private fun loop() {
        while (true) {
            val more = try {
                step()
            } catch (_: RuntimeException) {
                giveUp()
                false
            }
            synchronized(lock) {
                if (!more && owner == null && taken == null) {
                    thread = null
                    return
                }
                if (!resent && !news) lock.wait(STEP_MS)
            }
        }
    }

    /** False: nothing is left to do or to watch. */
    fun step(): Boolean {
        val inCall = phone.inCall()
        if (!active) synchronized(lock) {
            news = false
            resent = false
        }
        if (!inCall) {
            takenBack = false
            guardFailures = 0
            toldWaiting = false
            changes.clear()
            refused = false
            if (wasInCall) synchronized(lock) { preparedUntil = 0 }
        }
        wasInCall = inCall
        val early = took(inCall)
        val sound = synchronized(lock) { owner != null }
        try {
            judge?.look(SilenceJudge.Seen(inCall, sound, held.keys.toSet(), takenBack))?.let(::turn)
            val wanted = !takenBack && methods.known && (early || (inCall && sound))
            when {
                wanted && active -> watch()
                wanted -> if (nowMs() >= retryMs && guardFailures < GUARD_TRIES) apply() else if (!toldWaiting) {
                    toldWaiting = true
                    note("silence waits tries=$guardFailures")
                }
                active -> restore()
                else -> ready()
            }
        } catch (e: IOException) {
            note("silence gave up tries=${guardFailures + 1} why=${e.javaClass.simpleName}:${e.message?.take(80)}")
            giveUp()
        }
        tell()
        if (guard != null && !active && !prepared() && (!inCall || nowMs() - idleSince >= GUARD_IDLE_MS)) closeGuard()
        return active || takenBack || guard != null || prepared() || judge?.busy == true || synchronized(lock) { owner != null || taken != null }
    }

    /** Another way from here on, in the middle of a call. */
    private fun turn(next: SilenceMethods) {
        val before = methods
        if (next == before) return
        if (active && next.ear == before.ear) { // only the microphone; the rest is not touched
            synchronized(lock) { methods = next }
            (before.mic - next.mic.toSet() - next.ear.toSet()).forEach { putBack(it, force = false) }
            val safe = guard ?: throw IOException("no guard")
            next.mic.any { it in held || take(safe, it, emptyList(), null) }
            return
        }
        if (active) restore()
        synchronized(lock) { methods = next }
    }

    /** Whether the iPhone takes this call, or the one that begins now. */
    private fun took(inCall: Boolean): Boolean = synchronized(lock) {
        val it = taken ?: return false
        val now = nowMs()
        if (inCall) it.called = true
        val over = if (inCall) owner == null && now >= it.untilMs else it.called || now >= it.untilMs || now - it.sinceMs >= BEGIN_MS || !phone.mayTake()
        if (over) taken = null
        !over
    }

    private fun prepared() = synchronized(lock) { nowMs() < preparedUntil }

    /** Nothing is silent; but soon it may have to be. */
    private fun ready() {
        if (!prepared() || takenBack) return
        try {
            val known = guard
            if (known == null) {
                guard = startGuard()
                hereMs = nowMs()
                phone.warm()
            } else if (nowMs() - hereMs >= HERE_MS) {
                hereMs = nowMs()
                known.here()
            }
        } catch (e: IOException) {
            synchronized(lock) { preparedUntil = 0 } // the call itself tries again
            throw e
        }
    }

    private fun tell() {
        val silent = held.keys
        state = PhoneSilence(mic = methods.mic.any { it in silent }, ear = methods.ear.any { it in silent }, takenBack = takenBack)
    }

    private fun apply() {
        // Never without somebody who puts it back.
        val safe = guard ?: startGuard().also { guard = it }
        active = true
        judge?.applying(methods)
        synchronized(lock) {
            openedLater = false
            news = false
            resent = false
        }
        renews = 0
        resends = 0
        // Everything is read before anything is changed: volumes may read as something else under the mute, and end it.
        val firsts = listOfNotNull(methods.mic.firstOrNull(), methods.ear.firstOrNull()).distinct().associateWith { phone.read(it) }
        val volumes = if (methods.ear.firstOrNull() in ROUTES && methods.ear.any { it in ROUTES && phone.read(it) != null }) lowest() else emptyList()
        val kept = firsts.filterKeys { it !in held }.mapNotNull { (s, v) -> v?.let { Change(s, it, valueOf(s)) } }.plus(volumes).filter { it.original != it.value }
        safe.keepAll(kept)
        lower(safe, volumes)
        val lowMs = nowMs()
        methods.mic.any { it in held || take(safe, it, kept, firsts[it]) }
        val micMs = nowMs()
        methods.ear.any { it in held || take(safe, it, kept, firsts[it]) }
        val earMs = nowMs()
        if (ROUTES.none { it in held }) volumes().reversed().forEach { putBack(it, force = true) } // of no use alone
        kept.forEach { if (it.setting !in held) safe.clear(it.setting) }
        for (setting in volumes()) if (phone.read(setting) != held.getValue(setting).value) unseen(safe, setting)
        hereMs = nowMs()
        route = phone.route()
        mode = phone.mode()
        due.clear()
        renewedMs = hereMs
        hears(hereMs)
        note("silence cmd_ms=${hereMs - askedMs} low_ms=${lowMs - askedMs} mic_ms=${micMs - askedMs} ear_ms=${earMs - askedMs} held=${held.keys.joinToString(",")} floors=${floors.entries.joinToString(",")}")
    }

    /** From now on loud sound means that the phone plays it again. */
    private fun hears(now: Long) {
        inVain = 0
        deafUntil = now + DEAF_MS
        listens = held[Setting.VOICE_MUTE] != null
    }

    private fun volumes() = held.keys.filter { it in Setting.DEVICE_VOLUMES }

    /** What every volume is and should be, the one in use first. */
    private fun lowest(): List<Change> = phone.lowestVolumes().mapNotNull { (setting, value) ->
        val floor = if (setting in floors) floors[setting] ?: return@mapNotNull null else value
        phone.read(setting)?.let { Change(setting, it, floor) }
    }

    /** Before the mutes, the one in use first: what the others end is then at its lowest. */
    private fun lower(safe: SilenceGuard, volumes: List<Change>) {
        // In this order they are put back.
        volumes.forEach { held[it.setting] = Held(it.original, it.value) }
        for (v in volumes) if (v.original != v.value && !phone.write(v.setting, v.value)) refused(safe, v)
    }

    /** Not waited for, and not tried again in this process. */
    private fun refused(safe: SilenceGuard, v: Change) {
        val now = phone.read(v.setting)
        if (now != null && now >= v.value && now < v.original) { // as low as it goes
            floors[v.setting] = now
            held[v.setting] = Held(v.original, now)
            safe.keep(v.setting, v.original, now)
        } else {
            floors[v.setting] = null
            putBack(v.setting, force = true)
        }
    }

    private fun unseen(safe: SilenceGuard, setting: Setting) {
        val was = held.getValue(setting)
        blind += setting
        if (was.original != was.value) safe.keep(setting, was.original, null)
    }

    private fun valueOf(setting: Setting) = if (setting == Setting.VOICE_VOLUME) phone.minVoiceVolume() else 1

    private fun take(safe: SilenceGuard, setting: Setting, kept: List<Change>, read: Int?): Boolean {
        val planned = kept.firstOrNull { it.setting == setting }
        val original = planned?.original ?: read ?: phone.read(setting) ?: run {
            // Not even readable here: the next way may be.
            judge?.refused(setting)
            return false
        }
        val value = valueOf(setting)
        held[setting] = Held(original, value)
        if (original == value) { // by somebody else, who will also end it
            if (phone.read(setting) != value) phone.write(setting, value) // our volumes did
            return true
        }
        if (planned == null) safe.keep(setting, original, value)
        if (phone.write(setting, value)) return true
        putBack(setting, force = true)
        judge?.refused(setting)
        return false
    }

    private fun watch() {
        val now = nowMs()
        if (now - hereMs >= HERE_MS) {
            hereMs = now
            guard?.here()
        }
        var lowered = false
        // Volumes first: writing them may end the mute.
        for ((setting, was) in held.toList().sortedBy { it.first !in Setting.DEVICE_VOLUMES }) {
            val value = phone.read(setting)
            if (value == null || value == was.value || setting in blind) continue
            if (tooOften(now)) {
                // What somebody wants so much stays; the rest goes back.
                takenBack = true
                held.remove(setting)
                guard?.clear(setting)
                return restore()
            }
            again(setting, was, value)
            judge?.undone(setting)
            if (setting in Setting.DEVICE_VOLUMES) lowered = true
        }
        if (lowered && held[Setting.VOICE_MUTE]?.value == 1) {
            if (phone.read(Setting.VOICE_MUTE) == 1) renew(now) else phone.write(Setting.VOICE_MUTE, 1)
        }
        // With a new way of the sound, or a new state of the call, the test phone sends the call's volume to its hardware again, and forgets the mute that it
        // still claims. That takes it about 300 ms, or longer.
        val way = phone.route()
        val audio = phone.mode()
        val told = synchronized(lock) { (news || openedLater).also { news = false; openedLater = false } }
        val again = synchronized(lock) { resent.also { resent = false } }
        if (again) {
            resends++
            note("silence resend=$resends")
        }
        if (way != route || audio != mode || told || again) {
            route = way
            mode = audio
            due.clear()
            due += listOf(now, now + RENEW_SOON_MS, now + RENEW_LATE_MS)
        }
        val sure = due.removeAll { it <= now }
        if (sure || (now - renewedMs >= RENEW_EVERY_MS && isLow())) renew(now, sure)
    }

    /** The moment in which the mute is off is at the lowest volume that there is. */
    private fun isLow() = held[Setting.VOICE_MUTE] != null && phone.inUse()?.let { it in held } == true

    private fun renew(now: Long, sure: Boolean = true) {
        renewedMs = now
        renews++
        deafUntil = now + DEAF_MS
        for ((setting, was) in held.toList()) if (setting in PLAIN && was.value != 0) {
            phone.renew(setting, sure) {
                // Now they can be seen, and setting them costs nothing.
                if (setting == Setting.VOICE_MUTE) for (v in blind) held[v]?.let { if (phone.read(v) != it.value) phone.write(v, it.value) }
            }
        }
        deafUntil = nowMs() + DEAF_MS
    }

    private fun tooOften(now: Long): Boolean {
        while (changes.isNotEmpty() && now - changes.first() >= FIGHT_MS) changes.removeFirst()
        // A finger on a volume key is one change, not twenty a second.
        if (refused || changes.isEmpty() || now - changes.last() >= COUNT_MS) changes.addLast(now)
        return changes.size > FIGHT
    }

    private fun again(setting: Setting, was: Held, value: Int) {
        if (was.original == was.value) { // it was silent by somebody else before, who has ended that
            val safe = guard ?: throw IOException("no guard")
            safe.keep(setting, value, was.value)
            held[setting] = Held(value, was.value)
        }
        refused = !phone.write(setting, was.value)
    }

    private fun restore() {
        active = false
        idleSince = nowMs()
        listens = false
        due.clear()
        note("silence over_ms=${idleSince - askedMs} renews=$renews resends=$resends")
        val all = inOrder().map { putBack(it, force = it in blind) }
        blind.clear()
        if (false in all) closeGuard() // it has more patience
    }

    /** Volumes while the call is still mute, then the rest; what cannot be read under the mute comes after it. */
    private fun inOrder(): List<Setting> = held.keys.reversed().sortedBy { if (it !in Setting.DEVICE_VOLUMES) 1 else if (it in blind) 2 else 0 }

    /** [force]: whatever it is now. Otherwise what is no longer ours stays. */
    private fun putBack(setting: Setting, force: Boolean): Boolean {
        val was = held.remove(setting) ?: return true
        if (was.original == was.value) {
            // Our volumes may have ended a mute that was somebody else's.
            if (setting == Setting.VOICE_MUTE && phone.read(setting) == 0) phone.write(setting, was.value)
            return true
        }
        val now = phone.read(setting)
        // The headset is taken away also when the sound is not sent to it now.
        val mine = force || setting == Setting.FAKE_HEADSET || now == null || now == was.value
        val back = !mine || (now == was.original && setting != Setting.FAKE_HEADSET) || (1..TRIES).any {
            if (it > 1) pause(100)
            phone.write(setting, was.original)
        }
        if (back) guard?.clear(setting)
        return back
    }

    /** The guard is gone, or this phone fails: without a guard nothing may stay changed. */
    private fun giveUp() {
        guardFailures++
        retryMs = nowMs() + RETRY_MS
        active = false
        listens = false
        due.clear()
        for (setting in inOrder()) {
            try {
                putBack(setting, force = setting in blind)
            } catch (_: Exception) {
                // the next one
            }
        }
        held.clear()
        blind.clear()
        closeGuard()
        tell()
    }

    private fun closeGuard() {
        val old = guard ?: return
        guard = null
        try {
            old.finish()
        } catch (_: Exception) {
            // It puts back what is left when it is gone, or the next one does.
        }
    }

    companion object {
        const val STEP_MS = 100L

        /** So often within [FIGHT_MS] somebody may undo what we did before we give in. */
        const val FIGHT = 10
        const val FIGHT_MS = 10_000L
        const val COUNT_MS = 500L

        /** A phone rings for less. */
        const val PREPARED_MS = 60_000L

        /** From the iPhone's wish: until the call is there; until its sound runs; from the moment in which it was answered. */
        const val BEGIN_MS = 10_000L
        const val DIAL_MS = 20_000L
        const val SOUND_MS = 8_000L

        /** Without sound that ran before. */
        const val GAP_MS = 10_000L

        /** After a change: at once, and so much later. */
        const val RENEW_SOON_MS = 300L
        const val RENEW_LATE_MS = 1_000L
        const val RENEW_EVERY_MS = 2_000L

        /**
         * What the test phone captures of the call is behind the volume: measured with the hardware's volume at 0 its peaks were -33 to -60 dBFS, at 0.5 -9. Two frames, because
         * one may be a click; not just after we ended the mute for a moment ourselves; not where renewing does not help.
         */
        const val LOUD_DB = -24
        const val LOUD_FRAMES = 2
        const val DEAF_MS = 400L
        const val IN_VAIN_MS = 1_500L
        const val IN_VAIN = 3

        /** Writing these again changes nothing else. */
        private val PLAIN = setOf(Setting.MIC_MUTE, Setting.VOICE_MUTE)

        /** With these the volumes are held too: what they leave for a moment is at its lowest then. */
        private val ROUTES = setOf(Setting.VOICE_MUTE, Setting.FAKE_HEADSET)
        const val HERE_MS = 3_000L

        /** Audio that begins again soon, on another transport, finds it ready. */
        const val GUARD_IDLE_MS = 10_000L
        const val GUARD_TRIES = 3
        const val RETRY_MS = 1_000L
        private const val TRIES = 5
    }
}
