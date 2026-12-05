package dev.simbridge.shell

import dev.simbridge.server.SilenceReport
import dev.simbridge.server.SilenceReport.Known
import dev.simbridge.server.SilenceReport.TestOutcome
import java.io.Closeable

/** Decides how a phone is silenced, while its call goes on. [look] and what follows it come from the thread of [Silencer], the rest from any. Nothing here may block but [look] outside a call. */
internal interface SilenceJudge {
    /** Something is still to be done, also after the call. */
    val busy: Boolean

    /** It wants to know where the voice goes to. */
    val judging: Boolean

    /** For a call that begins, or goes on without what was told to [look]. */
    fun methods(): SilenceMethods

    /** [sound]: it runs in both directions. [gaveIn]: somebody else wins in this call. */
    class Seen(val inCall: Boolean, val sound: Boolean, val held: Set<Setting>, val gaveIn: Boolean)

    /** What should be silenced from now on; null: no opinion. */
    fun look(seen: Seen): SilenceMethods?

    /** Before the first of them is written. */
    fun applying(methods: SilenceMethods)

    /** The phone did not take it. */
    fun refused(setting: Setting)

    /** It was changed by somebody else, and is made again. */
    fun undone(setting: Setting)

    // Of the call's sound.
    fun heard(db: Int)
    fun said(db: Int)
    fun goes(toCall: Boolean)

    /** It ended by itself, in the middle of a call. */
    fun broke(capture: Boolean)

    /** The call is another one, or has another state. */
    fun news(active: Boolean)
}

/** The phone as [SilenceFinder] sees it. */
internal interface FinderPhone {
    /** A headset of the user, whose sound is not ours to take. */
    fun hasRealHeadset(): Boolean

    /** No call of any kind. */
    fun isIdle(): Boolean

    /** Outside a call: the phone would ring with its loudspeaker. Null: it does not say. */
    fun ringsLoud(): Boolean?

    /** Outside a call: what is played is played. Null: it does not say. Takes a moment. */
    fun outputIsFree(): Boolean?

    /** More than putting the settings back: whatever is known to help. */
    fun undoHard(way: Way)

    /** Levels of what this phone sends into the call, until closed; null: it does not let us. */
    fun openUplink(heard: (Int) -> Unit): Closeable?
}

/** Where [SilenceNotes] are kept. */
internal interface NotesStore {
    fun load(): String?
    fun save(text: String)
}

/**
 * Finds out how to silence a phone that nobody has tried: in real calls, and back at once when a call does not go on with it. First the call is heard as it is, then a [Way] is taken and watched; one after which the other
 * party is not heard any more, the iPhone's voice goes no further, or that the phone undoes again and again, is undone, and the next one comes. A call without sound is worse than a call that both phones play:
 * after the first [FREE_MS] there is one change more, and after that nothing is silenced. After the call this phone's own sound is looked at ([FinderPhone.ringsLoud]). What was found out is kept for this phone and this
 * version of its system.
 *
 * Phones that people have listened to ([SilenceMethods.of]) are silenced as it is written there, and nothing is tried on them but [startTest].
 *
 * Numbers about the sound only: nothing of it is kept. No Android classes.
 */
internal class SilenceFinder(
    private val profile: PhoneProfile,
    private val phone: FinderPhone,
    private val store: NotesStore,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : SilenceJudge {
    private val confirmed: SilenceMethods? = SilenceMethods.of(profile.model).takeIf { it.known }
    private val pulse = CallPulse(nowMs)

    private sealed interface Phase {
        /** No call with sound. */
        data object Idle : Phase

        /** The call as it is. */
        class Listen(val sinceMs: Long) : Phase

        /** [known]: it worked in another call. */
        class Use(val way: Way, val trial: Trial, val known: Boolean) : Phase

        /** Was it the way's fault? */
        class Recover(val way: Way, val fault: Fault, var sinceMs: Long) : Phase

        /** Nothing more in this call. */
        data object Nothing : Phase
    }

    private val lock = Any()
    private var notes = SilenceNotes.decode(store.load().orEmpty(), profile.build)
    private var phase: Phase = Phase.Idle

    /** For the sound log: numbers and names only. */
    val stage: String get() = synchronized(lock) {
        val way = (phase as? Phase.Use)?.way?.name ?: "-"
        "phase=${phase::class.simpleName} way=$way had_sound=$hadSound live=${pulse.live} said=${pulse.said} quiet_ms=${pulse.quietMs} stuck_ms=${pulse.stuckMs} test=${test != null}"
    }
    private var callMs = 0L
    private var lateChanges = 0
    private var hadSound = false

    /** What the phone undid in this call. */
    private val left = HashSet<Way>()
    private var called = false

    // After a call.
    private var dueMs = 0L
    private var looks = 0

    private var broken: Fault? = null
    private var isNews = false
    private var answered = false

    @Volatile
    private var micTrial: MicTrial? = null
    private var micTries = 0

    @Volatile
    private var test: SoundTest? = null

    /** The newest one, also when it is over. */
    @Volatile
    private var lastTest: SoundTest? = null

    @Volatile
    private var current = SilenceMethods.NONE

    init {
        val left = notes.open
        if (left != null && confirmed == null) {
            // It ended with it in use: the settings are put back by somebody else, and this looks after the rest.
            if (!notes.after) note(left, notes.of(left).failed(Fault.DIED))
            notes = notes.copy(after = true)
            dueMs = nowMs() + AFTER_MS
        } else if (left != null) {
            notes = notes.copy(open = null)
        }
        current = confirmed ?: remembered()
    }

    override val busy: Boolean get() = synchronized(lock) { notes.open != null || test != null }
    override val judging: Boolean get() = confirmed == null || test != null

    override fun methods(): SilenceMethods = current

    /** For a call that begins: only what is known to work. */
    private fun remembered(): SilenceMethods = known()?.let(::methods) ?: SilenceMethods.NONE

    private fun known(): Way? = profile.order.firstOrNull { usable(it) && notes.of(it).works }

    /** The next one to try. */
    private fun next(): Way? = known() ?: profile.order.firstOrNull(::usable)

    private fun usable(way: Way) = !notes.of(way).isOut && way !in left && !(way == Way.HEADSET && phone.hasRealHeadset())

    private fun methods(way: Way) = way.methods(mic = notes.mic == MicNote.REACHES)

    // --- From Silencer

    override fun look(seen: SilenceJudge.Seen): SilenceMethods? {
        if (!seen.inCall) {
            synchronized(lock) { over() }
            afterwards()
            return null
        }
        return synchronized(lock) {
            called = true
            inCall(seen).also { current = it }
        }
    }

    private fun inCall(seen: SilenceJudge.Seen): SilenceMethods {
        val begins = seen.sound && !hadSound
        hadSound = seen.sound
        test?.let { return testing(it, seen, begins) }
        if (confirmed != null) return confirmed
        if (seen.gaveIn) return gaveIn()
        if (phase == Phase.Idle) begin(seen)
        when (val p = phase) {
            is Phase.Listen -> listen(p, begins)
            is Phase.Use -> use(p, seen, begins)
            is Phase.Recover -> recover(p, seen, begins)
            Phase.Idle, Phase.Nothing -> Unit
        }
        isNews = false
        broken = null
        return wanted()
    }

    private fun wanted(): SilenceMethods = (phase as? Phase.Use)?.trial?.methods ?: if (phase == Phase.Idle) current else SilenceMethods.NONE

    private fun begin(seen: SilenceJudge.Seen) {
        val way = known()
        // Silent from the iPhone's wish on, before its sound.
        val early = way != null && way.setting in seen.held
        if (!seen.sound && !early) return
        callMs = nowMs()
        lateChanges = 0
        if (way == null) toListen() else phase = Phase.Use(way, Trial(methods(way), pulse, null, nowMs), known = true)
    }

    private fun toListen() {
        pulse.restart()
        phase = Phase.Listen(nowMs())
    }

    private fun listen(p: Phase.Listen, begins: Boolean) {
        if (begins || isNews) return toListen()
        if (nowMs() - p.sinceMs < LISTEN_MS || pulse.live < LISTEN_FRAMES || pulse.said < LISTEN_FRAMES) return
        if (pulse.quietMs >= Trial.DEAD_MS || pulse.stuckMs >= Trial.DEAD_MS) return
        val way = next()
        phase = if (way == null || !change()) Phase.Nothing else Phase.Use(way, Trial(methods(way), pulse, pulse.zeros, nowMs), known = false)
    }

    /** Whether one more is allowed. */
    private fun change(): Boolean {
        if (nowMs() - callMs < FREE_MS) return true
        return lateChanges++ < LATE_CHANGES
    }

    private fun use(p: Phase.Use, seen: SilenceJudge.Seen, begins: Boolean) {
        val trial = p.trial
        if (p.way == Way.HEADSET && phone.hasRealHeadset()) return toListen() // nobody's fault
        if (p.way.setting in seen.held) trial.applied()
        trial.answered = answered
        broken?.let { if (trial.sinceMs != null) return fault(p, it) }
        if (!seen.sound) { // nothing to measure
            if (p.way.setting !in seen.held && !p.known) toListen()
            return
        }
        if ((begins || isNews) && trial.sinceMs != null) return trial.again()
        trial.fault()?.let { return if (micHarms(it)) trial.again() else fault(p, it) }
        if (trial.isGood && !notes.of(p.way).works) note(p.way, notes.of(p.way).worked())
        if (trial.isGood && p.way == Way.MUTE) measureMic(p)
    }

    private fun fault(p: Phase.Use, fault: Fault) {
        stopMic()
        pulse.restart()
        if (fault == Fault.REFUSED || fault == Fault.FOUGHT) {
            left += p.way
            note(p.way, notes.of(p.way).failed(fault))
            return toListen()
        }
        phase = Phase.Recover(p.way, fault, nowMs())
    }

    private fun recover(p: Phase.Recover, seen: SilenceJudge.Seen, begins: Boolean) {
        if (!seen.sound || begins) { // it ended by itself, and is opened again in a moment
            p.sinceMs = nowMs()
            return pulse.restart()
        }
        val back = if (p.fault == Fault.NO_VOICE) pulse.said >= BACK_FRAMES else pulse.live >= BACK_FRAMES && pulse.said >= BACK_FRAMES
        if (!back && nowMs() - p.sinceMs < BACK_MS) return
        val before = notes.of(p.way)
        if (back) note(p.way, before.failed(p.fault)) else if (!before.works) note(p.way, before.doubted())
        toListen()
    }

    private fun gaveIn(): SilenceMethods {
        (phase as? Phase.Use)?.let { note(it.way, notes.of(it.way).failed(Fault.FOUGHT)) }
        stopMic()
        phase = Phase.Nothing
        return SilenceMethods.NONE
    }

    override fun applying(methods: SilenceMethods) {
        val way = Way.entries.firstOrNull { it.setting in methods.ear } ?: return
        if (confirmed == null) synchronized(lock) { if (notes.open != way || notes.after) save(notes.copy(open = way, after = false)) }
    }

    override fun refused(setting: Setting) {
        trial(setting)?.refused()
        if (setting == Setting.MIC_MUTE) synchronized(lock) {
            test?.refusedMic()
            if (micTrial != null) mic(MicNote.STOPS)
            (phase as? Phase.Use)?.let { it.trial.methods = it.way.methods(mic = false) }
        }
    }

    override fun undone(setting: Setting) {
        trial(setting)?.undone()
    }

    private fun trial(setting: Setting): Trial? = synchronized(lock) { test?.trial ?: (phase as? Phase.Use)?.trial }?.takeIf { setting in it.methods.ear }

    // --- The microphone, where the phone is mute

    private class MicTrial(val sinceMs: Long, val uplink: Closeable, val voice: VoiceInUplink) {
        var mutedMs: Long? = null
    }

    /** Only if this phone shows the voice that goes into the call; then with the microphone mute, for as long as that voice needs to be seen or missed. */
    private fun measureMic(p: Phase.Use) {
        val running = micTrial
        if (running == null) {
            if (notes.mic != MicNote.UNKNOWN || micTries >= MIC_TRIES) return
            micTries++
            val voice = VoiceInUplink()
            val uplink = phone.openUplink(voice::uplink)
            if (uplink == null) return mic(MicNote.NOT_SEEN)
            micTrial = MicTrial(nowMs(), uplink, voice)
            return
        }
        val muted = running.mutedMs
        if (muted == null) {
            when {
                running.voice.found -> {
                    running.voice.mark()
                    running.mutedMs = nowMs()
                    p.trial.methods = p.way.methods(mic = true)
                }
                running.voice.loud >= MIC_FRAMES -> mic(MicNote.NOT_SEEN)
                nowMs() - running.sinceMs >= MIC_MS -> stopMic() // nobody spoke: another time
            }
            return
        }
        when (running.voice.stays) {
            true -> mic(MicNote.REACHES)
            false -> mic(MicNote.STOPS)
            null -> if (nowMs() - muted >= MIC_MUTED_MS) stopMic()
        }
        if (micTrial == null) p.trial.methods = methods(p.way)
    }

    private fun mic(result: MicNote) {
        save(notes.copy(mic = result))
        stopMic()
    }

    private fun stopMic() {
        micTrial?.let { runCatching { it.uplink.close() } }
        micTrial = null
    }

    /** The call's sound is worse since the uplink is looked at. */
    private fun micHarms(fault: Fault): Boolean {
        val running = micTrial ?: return false
        if (running.mutedMs != null || fault == Fault.REFUSED || fault == Fault.FOUGHT) return false
        mic(MicNote.HARMFUL)
        return true
    }

    // --- After the call

    private fun over() {
        if (called) {
            called = false
            hadSound = false
            left.clear()
            stopMic()
            micTries = 0
            answered = false
            broken = null
            test?.let { endTest(SilenceReport.TestState.CALL_ENDED) }
            (phase as? Phase.Recover)?.let { p -> if (!notes.of(p.way).works) note(p.way, notes.of(p.way).doubted()) }
            phase = Phase.Idle
            if (notes.open != null && !notes.after) {
                save(notes.copy(after = true))
                dueMs = nowMs() + AFTER_MS
                looks = 0
            }
        }
        current = confirmed ?: remembered()
    }

    private fun afterwards() {
        val way = synchronized(lock) { notes.open?.takeIf { notes.after && nowMs() >= dueMs } } ?: return
        if (!phone.isIdle()) return
        val fine = phone.outputIsFree() != false && phone.ringsLoud() != false
        if (!phone.isIdle()) return // that was measured in a call
        val hard = synchronized(lock) {
            looks++
            dueMs = nowMs() + AFTER_MS
            if (!fine && looks == 2) note(way, notes.of(way).failed(Fault.OUTPUT)) // the first time it may be the tones at the end of the call
            // What is left then needs a restart of the phone.
            val over = fine || looks > HARD_TRIES + 1
            if (over) save(notes.copy(open = null, after = false))
            current = confirmed ?: remembered()
            !over && looks >= 2
        }
        if (hard) phone.undoHard(way)
    }

    // --- From the call's sound

    override fun heard(db: Int) = pulse.heard(db)

    override fun said(db: Int) {
        pulse.said(db)
        micTrial?.voice?.said(db)
        test?.voice?.said(db)
    }

    override fun goes(toCall: Boolean) = pulse.goes(toCall)

    override fun broke(capture: Boolean) = synchronized(lock) { broken = if (capture) Fault.NO_SOUND else Fault.NO_VOICE }

    override fun news(active: Boolean) = synchronized(lock) {
        isNews = true
        if (active) answered = true
    }

    // --- The user's own test

    /** False: there is no call with sound that is silenced, or it runs already. */
    fun startTest(): Boolean {
        val order = profile.order // may have to ask the phone
        return synchronized(lock) { startTest(order) }
    }

    private fun startTest(order: List<Way>): Boolean {
        if (test != null || !hadSound) return false
        stopMic()
        val ways = order.filter { it != Way.HEADSET || !phone.hasRealHeadset() }
        val fresh = SoundTest(ways, pulse, nowMs) { if (notes.mic == MicNote.HARMFUL) null else phone.openUplink(it) }
        test = fresh
        lastTest = fresh
        return true
    }

    fun stopTest() = synchronized(lock) { if (test != null) endTest(SilenceReport.TestState.STOPPED) }

    private fun testing(running: SoundTest, seen: SilenceJudge.Seen, begins: Boolean): SilenceMethods {
        val wanted = running.look(seen, begins, broken)
        broken = null
        isNews = false
        if (seen.gaveIn) endTest(SilenceReport.TestState.STOPPED) else if (running.isOver) endTest(SilenceReport.TestState.DONE)
        return if (test == null) backFromTest() else wanted
    }

    private fun endTest(state: SilenceReport.TestState) {
        val done = test ?: return
        done.end(state)
        test = null
        if (confirmed == null) learn(done)
        current = backFromTest()
    }

    private fun backFromTest(): SilenceMethods {
        if (confirmed != null) return confirmed
        if (phase != Phase.Idle || hadSound) {
            lateChanges = 0
            callMs = nowMs()
            toListen()
        }
        return wanted()
    }

    private fun learn(done: SoundTest) {
        for ((step, result) in done.results) {
            val way = when (step) {
                SilenceReport.TestStep.HEADSET -> Way.HEADSET
                SilenceReport.TestStep.MUTE -> Way.MUTE
                else -> continue
            }
            val fault = when (result.outcome) {
                TestOutcome.WORKS -> null
                TestOutcome.REFUSED -> Fault.REFUSED
                TestOutcome.NO_SOUND -> Fault.NO_SOUND
                TestOutcome.NO_VOICE -> Fault.NO_VOICE
                TestOutcome.FOUGHT -> Fault.FOUGHT
                else -> continue
            }
            // The user asked for it, so what came out counts whatever was known.
            val heard = notes.of(way).silent
            note(way, if (fault == null) WayNote(silent = heard).worked() else WayNote(silent = heard).failed(fault))
        }
        done.mic?.let { save(notes.copy(mic = it)) }
    }

    /** What the user heard of this phone during a step of the test. */
    fun listened(step: SilenceReport.TestStep, silent: Boolean) = synchronized(lock) {
        val way = Way.entries.firstOrNull { it.name == step.name } ?: return@synchronized
        if (confirmed != null) return@synchronized
        val before = notes.of(way)
        note(way, if (silent) before.copy(silent = true, fault = before.fault.takeIf { it != Fault.AUDIBLE }, faults = if (before.fault == Fault.AUDIBLE) 0 else before.faults) else before.failed(Fault.AUDIBLE).copy(silent = false))
        if (phase == Phase.Idle) current = remembered()
    }

    /** Everything that was found out, by the user's wish. */
    fun forget() = synchronized(lock) {
        val kept = SilenceNotes(profile.build, open = notes.open, after = notes.after)
        save(kept)
        lastTest = test
        if (phase == Phase.Idle) current = confirmed ?: remembered()
    }

    fun report(): SilenceReport = synchronized(lock) {
        SilenceReport(
            confirmed = confirmed != null,
            ways = if (confirmed != null) emptyMap() else Way.entries.associate { way -> SilenceReport.TestStep.valueOf(way.name) to known(way) },
            mic = if (confirmed != null) SilenceReport.Mic.UNKNOWN else SilenceReport.Mic.valueOf(notes.mic.name),
            inCall = hadSound,
            test = lastTest?.state ?: SilenceReport.TestState.NONE,
            step = test?.step,
            leftMs = test?.leftMs ?: 0,
            results = lastTest?.results.orEmpty(),
        )
    }

    private fun known(way: Way): Known {
        val n = notes.of(way)
        return when {
            way !in profile.order -> Known.NOT_THERE
            n.isOut -> Known.valueOf((n.fault ?: Fault.NO_SOUND).name)
            n.works -> if (n.silent == true) Known.HEARD_SILENT else Known.WORKS
            else -> Known.NOT_TRIED
        }
    }

    // --- Notes

    private fun note(way: Way, note: WayNote) = save(notes.with(way, note))

    private fun save(now: SilenceNotes) {
        if (now == notes) return
        notes = now
        runCatching { store.save(now.encode()) } // it will be found out again
    }

    companion object {
        /** The call is heard as it is for so long, with so many frames each way. */
        const val LISTEN_MS = 1_000L
        const val LISTEN_FRAMES = 25

        /** Changes are free for so long after the sound began. */
        const val FREE_MS = 10_000L
        const val LATE_CHANGES = 1

        /** It was the way's fault if the sound is back so soon without it. */
        const val BACK_MS = 2_500L
        const val BACK_FRAMES = 10

        /** The tones at the end of a call, and the silence that is played after them. */
        const val AFTER_MS = 3_000L
        const val HARD_TRIES = 3

        const val MIC_TRIES = 2
        const val MIC_MS = 20_000L
        const val MIC_MUTED_MS = 8_000L

        /** A voice of this many frames that is not in the uplink is never there. */
        const val MIC_FRAMES = 300
    }
}
