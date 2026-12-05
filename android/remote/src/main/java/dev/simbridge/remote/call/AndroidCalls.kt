package dev.simbridge.remote.call

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.R
import dev.simbridge.remote.RemoteLink
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.audio.AndroidSound
import dev.simbridge.remote.audio.CallAudio
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.audio.PumpDevice
import dev.simbridge.remote.audio.SoundCarrier
import dev.simbridge.remote.audio.SoundNumbers
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.sync.SendOutcome
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * The calls of the SIM phone on this Android phone: what the app's screens use. Everything may be called from any thread. It joins [RemoteCalls] (what is true) with
 * Telecom, the notifications and the sound of this phone.
 */
class AndroidCalls internal constructor(private val context: Context, private val link: RemoteLink, private val phones: StateFlow<RemotePhone?>) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "simbridge-sound").apply { isDaemon = true } }
    private val problems = CoroutineExceptionHandler { _, _ -> } // may quote user data: not logged
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + problems)
    private val loop = link.loop
    private val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** Numbers about the sound of the last calls, for a problem report. */
    val numbers = SoundNumbers()

    private val notices = CallNotices(context, ::sim, isWaiting = { state.value.talking != null })
    private val system = TelecomSystem(context, loop, notices)
    private val power = CallPower(context)
    private val saver = context.getSystemService(PowerManager::class.java)
    private val carrier = SoundCarrier(loop, link.ways, isSaving = { saver.isPowerSaveMode })
    private val device: PumpDevice = PumpDevice(loop, worker, AndroidSound(worker) { on -> loop.post { silenced(on) } }) { mayRecord }
    private val audio = CallAudio(
        loop, carrier::open, device, link::setCallActive, numbers, log = if (debug) { text -> Log.d("SimBridge.sound", text) } else null,
    )
    private val calls = RemoteCalls(loop, link::ask, Outputs(system), audio, clockMs = SystemClock::elapsedRealtime)

    private val states = MutableStateFlow(CallsState())
    val state: StateFlow<CallsState> get() = states

    private val troubles = MutableSharedFlow<CallProblem>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** What the user should read, when it happens. */
    val troubleFlow: SharedFlow<CallProblem> get() = troubles

    // On the loop.
    private var outputs = SoundOutputs()
    private var over: TransportKind? = null
    private var phone: String? = null

    /** [CallService] is in the foreground. */
    @Volatile
    private var inService = false

    init {
        calls.onChange = ::publish
        calls.onProblem = { troubles.tryEmit(it) }
        calls.nameOf = ::nameOf
        calls.isBlocked = { number -> !EmergencyNumbers.contains(number) && phones.value?.blocks?.blocksCall(number) == true }
        carrier.onSound = { publish() }
        scope.launch {
            // Contacts are read after the process was started for a call.
            phones.collectLatest { phone -> phone?.directory?.collect { loop.post { calls.namesChanged(); publish() } } }
        }
    }

    private fun nameOf(number: String): String? = phones.value?.directory?.value?.of(number)?.name?.takeIf { it.isNotEmpty() }

    /** Which SIM, with two of them. */
    private fun sim(id: String): String? {
        val info = phones.value?.info?.state?.value ?: return null
        val subscription = state.value.lines.firstOrNull { it.id == id }?.call?.subscription ?: return null
        return if (info.sims.size < 2) null else info.sims.firstOrNull { it.subscription == subscription }?.let { it.carrier.ifEmpty { it.name } }
    }

    // ------------------------------------------------------------ from the link, on the loop

    internal fun incoming(message: Incoming): Boolean = calls.receive(message.envelope, message.session)

    internal fun linkChanged(new: RemoteState) {
        // Another SIM phone, or none: nothing of the old one's calls is true.
        if (phone != null && new.phone != phone || new.phase == RemoteState.Phase.STOPPED) calls.reset()
        phone = new.phone
        over = if (new.pairing) null else new.activeKind
        calls.linkChanged(over)
        publish()
    }

    /** What Telecom says about the outputs is for the screens. */
    private inner class Outputs(private val real: CallSystem) : CallSystem by real {
        override var events: CallSystem.Events
            get() = real.events
            set(value) {
                real.events = object : CallSystem.Events by value {
                    override fun onOutputs(outputs: SoundOutputs) {
                        if (outputs.current?.id != this@AndroidCalls.outputs.current?.id) audio.routeChanged()
                        this@AndroidCalls.outputs = outputs
                        publish()
                    }
                }
            }
    }

    private fun silenced(on: Boolean) = device.events.onSilenced(on)

    private fun publish() {
        val new = CallsState.of(calls, carrier.sound, over, outputs, ::nameOf)
        val old = states.value
        if (new == old) return
        states.value = new
        main.post { shown(new) }
    }

    /** The service, the notification, and what keeps this phone awake. On the main thread. */
    private fun shown(new: CallsState) {
        if (new != states.value) return // a newer one is on its way
        val line = new.talking
        power.set(new.isHere, sound = new.audio is CallAudioState.Active, overWifi = (new.way?.kind ?: new.over) == TransportKind.TCP)
        knock(new)
        if (line == null) {
            CallService.stop(context)
            notices.over()
        } else {
            if (!inService) CallService.start(context)
            notices.update(line, inService)
        }
    }

    internal fun inService(on: Boolean) {
        inService = on
    }

    internal fun notice(line: CallLine?, inService: Boolean): Notification = notices.ongoing(line, inService)

    // ------------------------------------------------------------ for the screens

    /** An emergency number, a code of the network and the like are refused ([troubleFlow] says why). [CallScreens] shows what becomes of it. */
    fun place(number: String, subscription: Int = 0) = loop.post { calls.place(number, subscription) }

    /** [holding]: another call here goes on hold for it, otherwise it is ended. */
    fun answer(id: String, holding: Boolean = true) = loop.post { calls.answer(id, holding) }

    /** Hangs up or rejects. */
    fun end(id: String) = loop.post { calls.end(id) }

    /** Rejects, and the SIM phone sends [text] to the caller; it is in the conversation like any other. Only by the user's touch. */
    fun reject(id: String, text: String) {
        val number = state.value.lines.firstOrNull { it.id == id }?.call?.number.orEmpty()
        val subscription = state.value.lines.firstOrNull { it.id == id }?.call?.subscription ?: 0
        scope.launch {
            val sync = phones.value?.messageSync
            val messages = phones.value?.messages
            val job = if (sync == null || messages == null || !RemoteCalls.canText(number)) null else sync.begin(text, messages.open(number), subscription)
            if (job == null || sync == null) return@launch end(id)
            loop.post {
                val asked = calls.reject(id, job.text, job.clientId) { outcome ->
                    scope.launch {
                        // calls.md: an older SIM phone says nothing of the text for 10 s; then it is sent like any other, with the same id.
                        if (outcome == RejectOutcome.REJECTED) delay(STATUS_MS)
                        sync.end(
                            job,
                            when (outcome) {
                                RejectOutcome.REJECTED -> SendOutcome.ACCEPTED
                                RejectOutcome.NOT_REJECTED -> SendOutcome.NOT_SENT
                                RejectOutcome.UNKNOWN -> SendOutcome.UNKNOWN
                            },
                        )
                    }
                }
                if (!asked) scope.launch { sync.end(job, SendOutcome.NOT_SENT) }
            }
        }
    }

    /** The ringing stops here; the call goes on ringing without a sound. */
    fun silence(id: String) {
        main.post { notices.silence(id) }
    }

    fun setMuted(id: String, on: Boolean) = loop.post { calls.setMuted(id, on) }
    fun playTones(id: String, digits: String) = loop.post { calls.playTones(id, digits) }
    fun setHeld(id: String, on: Boolean) = loop.post { calls.setHeld(id, on) }
    fun swap() = loop.post { calls.swap() }

    /** The user goes on with it on the SIM phone. */
    fun giveToPhone(id: String) = loop.post { calls.giveToPhone(id) }

    /** The user takes a call of the SIM phone here. */
    fun takeHere(id: String) = loop.post { calls.takeHere(id) }
    fun select(output: SoundOutput) = loop.post { system.select(output) }
    fun setSpeaker(on: Boolean) = loop.post { (if (on) outputs.speaker else outputs.quiet)?.let(system::select) }

    val mayRecord: Boolean get() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** A screen of the app is looked at, or the microphone was allowed: now Android gives what it refused to a service in the background. */
    fun visible() {
        loop.post {
            audio.microphoneChanged()
            publish()
        }
        main.post { if (state.value.talking != null) CallService.start(context) }
    }

    /** Whether an incoming call may fill the lock screen. Android 14 and later let the user take that away; then there is only a banner. */
    val mayFillScreen: Boolean get() = Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    /** This device has Telecom at all. Some tablets do not: nothing rings there. */
    val hasTelecom: Boolean get() = context.getSystemService(TelecomManager::class.java) != null && context.packageManager.hasSystemFeature(FEATURE)

    /** What the user may send to a caller instead of answering: the own words, or these. */
    var rejectTexts: List<String>
        get() = RejectTexts.load(prefs.getString(TEXTS, null)) ?: listOf(R.string.simbridge_remote_text_1, R.string.simbridge_remote_text_2, R.string.simbridge_remote_text_3).map(context::getString)
        set(value) = prefs.edit().putString(TEXTS, RejectTexts.save(value)).apply()

    private val prefs get() = context.getSharedPreferences("simbridge_remote_calls", Context.MODE_PRIVATE)

    // ------------------------------------------------------------ the knocking of a second call

    private var tones: ToneGenerator? = null

    private fun knock(new: CallsState) {
        val wanted = new.talking != null && new.ringing != null && new.audio is CallAudioState.Active
        if (!wanted) {
            tones?.release()
            tones = null
        } else if (tones == null) {
            tones = try {
                ToneGenerator(AudioManager.STREAM_VOICE_CALL, VOLUME).also { it.startTone(ToneGenerator.TONE_SUP_CALL_WAITING) }
            } catch (_: RuntimeException) {
                null // no sound for it: the banner is there
            }
        }
    }

    companion object {
        private const val TEXTS = "texts"
        private const val STATUS_MS = 10_000L
        private const val VOLUME = 60

        /** PackageManager.FEATURE_TELECOM is of Android 13; this one was before it, and stayed. */
        @SuppressLint("InlinedApi")
        private const val FEATURE = PackageManager.FEATURE_CONNECTION_SERVICE

        /** The role is another one now. */
        fun forget(context: Context) = TelecomSystem.forget(context)
    }
}

/** The texts as they are kept: one in each line. Pure. */
object RejectTexts {
    const val MOST = 6

    /** One SMS in any script. */
    const val LONGEST = 300

    /** Null: never saved. */
    fun load(saved: String?): List<String>? = saved?.lines()?.filter { it.isNotEmpty() }

    fun save(texts: List<String>): String =
        texts.map { it.replace(Regex("\\s+"), " ").trim().take(LONGEST) }.filter { it.isNotEmpty() }.take(MOST).joinToString("\n")
}

/** What keeps the CPU and the Wi-Fi awake for a call. On the main thread. */
private class CallPower(context: Context) {
    private val cpu = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimBridge:call").apply { setReferenceCounted(false) }

    /** Without it a Wi-Fi with the screen off wakes up several times a second only, which is heard. */
    @Suppress("DEPRECATION") // the mode of Android 10 to 13; later ones take it for the other one
    private val wifi = context.getSystemService(WifiManager::class.java)
        ?.createWifiLock(if (Build.VERSION.SDK_INT >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SimBridge:call")?.apply { setReferenceCounted(false) }

    fun set(isHere: Boolean, sound: Boolean, overWifi: Boolean) {
        // Never left behind, whatever happens.
        if (isHere) { if (!cpu.isHeld) cpu.acquire(LONGEST_MS) } else if (cpu.isHeld) cpu.release()
        val wanted = sound && overWifi
        if (wifi == null || wifi.isHeld == wanted) return
        if (wanted) wifi.acquire() else wifi.release()
    }

    private companion object {
        const val LONGEST_MS = 4 * 3_600_000L
    }
}
