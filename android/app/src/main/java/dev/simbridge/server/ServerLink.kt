package dev.simbridge.server

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import dev.simbridge.adb.AdbLog
import dev.simbridge.checkup.SoundSeen
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.audio.CallAudioPort
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The app's side of the shell server: hands out connections ([attach]), keeps the session alive,
 * and runs the [Supervisor]. All state is on the main thread; requests run on [io].
 */
internal class ServerLink private constructor(private val context: Context) : Supervisor.Effects {
    /** [block]: what stands in the way, in [Supervisor.State.WAITING]. */
    class Snapshot(
        val state: Supervisor.State, val detail: String, val output: String, val block: Block? = null, val recovery: Recovery = Recovery(),
        /** Wireless debugging refused our key the last time, so pairing is needed again. */
        val forgotten: Boolean = false,
        /** The helper is of another version of the app, and works. */
        val oldCode: Boolean = false,
        val renewal: Renewal = Renewal(),
    )

    /** The helper's pairing renews itself. [renewedMs] 0: not yet. */
    data class Renewal(val on: Boolean = false, val renewedMs: Long = 0, val failed: Boolean = false)

    /** [allowed]: the user wants SimBridge to turn Wireless debugging on by itself. Useless without the permission. */
    data class Recovery(val allowed: Boolean = false, val did: Did = Did.NOTHING)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadScheduledExecutor()
    private val prefs = context.getSharedPreferences("server", Context.MODE_PRIVATE)
    private val supervisor = Supervisor(this)
    private val timer = Runnable { supervisor.onTimer() }
    private val phone = PhoneWorld(
        context, main,
        onTimer = { door.onTimer() }, onWifi = { door.onWifi(it); oldCode.onWay() }, onSetting = { door.onSetting(); oldCode.onWay() }, onShutdown = { door.onShutdown() },
        onMemory = { publish() },
    )
    private val door: WirelessDoor = WirelessDoor(phone, object : WirelessDoor.Out {
        override fun go() = startThroughAdb()

        override fun blocked(block: Block) {
            starter?.cancel()
            starter = null
            supervisor.onBlocked(block.says)
        }

        override fun unblocked() = supervisor.onWay()
        override fun working(text: String) = supervisor.note(text)
    })

    private val oldCode: OldCode = OldCode(object : OldCode.World {
        private val sound = context.getSystemService(AudioManager::class.java)
        override fun inCall() = sound.mode != AudioManager.MODE_NORMAL
        override val reachable get() = door.reachable && starter == null

        override fun endSession() {
            AdbLog.i("server: of another version; asked to make room")
            session?.link?.close()
        }

        override fun replace(then: (Boolean) -> Unit) {
            AdbLog.i("server: of another version; replacing it")
            enrollUntil = SystemClock.elapsedRealtime() + ENROLL_MS
            AdbServerStarter(context, replace = true, onLaunched = { then(it == Supervisor.Launched.STARTED) }, onFailed = { _, _ -> then(false) }, whenIdle = true).start()
        }

        override fun later(delayMs: Long, action: () -> Unit) {
            main.postDelayed(action, delayMs)
        }
    })
    private val notice = SoundGoneNotice(context)
    private val gone = SoundGone(notice::show, notice::hide, later = { delayMs, action -> main.postDelayed(action, delayMs) })

    /** Only while a server is being started: a try must not stop in the middle because the phone falls asleep. */
    private val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simbridge:helper-start")
        .apply { setReferenceCounted(false) }

    private val renewWorld: RenewWorld = RenewWorld(context, main, prefs, object : RenewWorld.Helper {
        override val wanted get() = this@ServerLink.wanted
        override val canRenew get() = session?.client?.canRenew == true
        override val pairedAtMs get() = this@ServerLink.pairedAtMs

        override fun <T> ask(request: (ClientSession) -> T, then: (T?, String?) -> Unit) {
            val live = session ?: return then(null, null)
            execute {
                val (result, why) = try {
                    request(live.client) to null
                } catch (e: RemoteError) {
                    null to RENEW_WORDS.firstOrNull { it in e.message.orEmpty() }
                } catch (_: Exception) {
                    live.link.close() // unknown state: reconnect
                    null to null
                }
                main.post { then(result, why) }
            }
        }

        override fun onRenewed() {
            notePairing()
            SimBridgeLink.noteKeyRenewed(context)
            SimBridgeLink.onCheckupChanged()
            publish()
        }

        override fun onChanged() = publish()
    })
    private val renewal = KeyRenewal(renewWorld).also { renewWorld.onScreenOn = it::interrupt }

    /** The user's switch, after a confirmation. Off at once; also when the helper is switched off. */
    fun renewKey(on: Boolean) {
        if (!on) renewal.interrupt()
        renewWorld.on = on
        renewal.look()
    }

    /** Now and then. */
    fun lookAtKey() = renewal.look()

    @Volatile // call audio asks from its own thread
    private var session: Live? = null
    private val audio = Executors.newSingleThreadExecutor { action ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                action.run()
            },
            "simbridge-call-audio",
        ).apply { isDaemon = true }
    }
    private var handshaking = false
    private var enrollUntil = 0L
    private var starter: AdbServerStarter? = null
    private var output = ""
    private val listeners = LinkedHashSet<(Snapshot) -> Unit>()

    @Volatile // the link asks from its own thread
    var current = Snapshot(Supervisor.State.OFF, "Not started.", "")
        private set

    private class Live(val link: LinkFd, val client: ClientSession)

    /** What the user asked for; survives restarts of the app. Written at once: a stop must not be lost. */
    var wanted: Boolean
        get() = prefs.getBoolean("wanted", false)
        private set(value) {
            prefs.edit().putBoolean("wanted", value).commit()
        }

    fun listen(listener: (Snapshot) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun unlisten(listener: (Snapshot) -> Unit) {
        listeners.remove(listener)
    }

    // --- User actions (main thread) ---

    /** [tap]: the user asked for it just now. */
    fun enable(tap: Boolean = false) {
        wanted = true
        door.start()
        phone.start()
        if (tap) door.retry()
        supervisor.enable()
    }

    /** The phone restarted or the app was updated. */
    fun recover() {
        if (supervisor.state != Supervisor.State.CONNECTED) door.recover()
    }

    /** Wireless debugging took our key just now. */
    fun onPaired() {
        forgotten = false
        door.retry()
        supervisor.onWay()
    }

    fun disable() {
        wanted = false
        starter?.cancel()
        starter = null
        phone.stop()
        door.stop()
        supervisor.disable()
    }

    /** With a code, so that Android counts its days from here. */
    fun notePairing() {
        prefs.edit().putLong("paired_at", System.currentTimeMillis()).apply()
    }

    /** The last pairing that we know of, 0 = unknown. */
    val pairedAtMs: Long get() = prefs.getLong("paired_at", 0)

    private var forgotten = false

    fun showStatus() = request("status") { c ->
        c.ping()
        (c.version() + c.status()).entries.joinToString("\n") { "${it.key}: ${it.value}" } + "\nping: ok"
    }

    /** Only from the confirmed button press, which is also the consent to use it. */
    fun grantSecureSettings() {
        phone.consent = true
        if (phone.permitted) {
            door.onConsent()
            publish()
            return
        }
        request("grant", then = door::onConsent) { c ->
            c.grantSecureSettings()
            "WRITE_SECURE_SETTINGS granted."
        }
    }

    /** The permission stays (only uninstalling takes it back), but it is not used any more. */
    fun stopRecovery() {
        phone.consent = false
        door.onConsent()
        publish()
    }

    /** Only from the confirmed button press. */
    fun grantCallControl() = request("call control") { c ->
        c.grantCallControl()
        "MANAGE_ONGOING_CALLS allowed."
    }

    private fun request(name: String, then: () -> Unit = {}, action: (ClientSession) -> String) {
        val live = session
        if (live == null) {
            show(output = "$name: not connected to the server")
            return
        }
        execute {
            val text = try {
                action(live.client)
            } catch (e: RemoteError) {
                "$name: ${e.message}"
            } catch (e: Exception) {
                live.link.close() // unknown state: reconnect
                "$name failed: ${e.message ?: e.javaClass.simpleName}"
            }
            AdbLog.i("server $name: ${text.replace('\n', ' ')}")
            main.post {
                then()
                show(output = text)
            }
        }
    }

    // --- Internet sharing (any thread) ---

    /** A server that knows it is connected. */
    val canShare: Boolean get() = session?.client?.canShare == true

    /** And this one knows the way over Bluetooth too. */
    val canShareBluetooth: Boolean get() = session?.client?.canShareBluetooth == true

    /** [then] gets null when there was no answer. Nothing of it is logged: it holds the hotspot's password. */
    fun share(request: (ClientSession) -> ShareReport, then: (ShareReport?) -> Unit) {
        val live = session?.takeIf { it.client.canShare }
        if (live == null) {
            main.post { then(null) }
            return
        }
        execute {
            val report = try {
                request(live.client)
            } catch (_: RemoteError) {
                null
            } catch (_: Exception) {
                live.link.close() // unknown state: reconnect
                null
            }
            main.post { then(report) }
        }
    }

    // --- Settings that the iPhone may change (any thread) ---

    /** A server that knows it is connected. */
    val canControl: Boolean get() = session?.client?.canControl == true

    /** [then] gets null when there was no answer. */
    fun control(request: (ControlRequests) -> ControlReport, then: (ControlReport?) -> Unit) {
        val live = session?.takeIf { it.client.canControl }
        if (live == null) {
            main.post { then(null) }
            return
        }
        execute {
            val report = try {
                request(live.client)
            } catch (_: RemoteError) {
                null
            } catch (_: Exception) {
                live.link.close() // unknown state: reconnect
                null
            }
            main.post { then(report) }
        }
    }

    // --- How this phone is kept silent in calls ---

    val silence: SilenceCenter = SilenceCenter(object : SilenceCenter.World {
        override val connected get() = session?.client?.canSilenceTest == true
        override val wanted get() = silencePhone
        override var stored: String?
            get() = prefs.getString("silence_$soundKey", null)
            set(value) = prefs.edit().putString("silence_$soundKey", value).apply()

        override fun ask(request: (SilenceRequests) -> SilenceReport, then: (SilenceReport?) -> Unit) = fromHelper(request, then)

        override fun later(delayMs: Long, action: () -> Unit) {
            main.postDelayed(action, delayMs)
        }

        override fun changed() = publish()
    })

    /** Numbers about the sound of the last calls, as the helper has them. [then] gets null when there was no answer; main thread. */
    fun soundNumbers(then: (String?) -> Unit) = fromHelper({ it.soundNumbers() }, then)

    // --- Writing messages (any thread) ---

    /** A server that knows it is connected. */
    val canAllowMessages: Boolean get() = session?.client?.canAllowMessages == true

    /** [then] gets whether it is allowed now, null when there was no answer. */
    fun allowMessages(on: Boolean, then: (Boolean?) -> Unit) = fromHelper({ it.allowMessages(on) }, then) { it.canAllowMessages }

    private fun <T> fromHelper(request: (ClientSession) -> T, then: (T?) -> Unit, can: (ClientSession) -> Boolean = { it.canSilenceTest }) {
        val live = session?.takeIf { can(it.client) }
        if (live == null) {
            main.post { then(null) }
            return
        }
        execute {
            val answer = try {
                request(live.client)
            } catch (_: RemoteError) {
                null
            } catch (_: Exception) {
                live.link.close() // unknown state: reconnect
                null
            }
            main.post { then(answer) }
        }
    }

    // --- Call audio (any thread) ---

    /** Takes effect the next time audio starts. */
    var audioSource: AudioSource
        get() = AudioSource.of(prefs.getInt("audio_source", 0)) ?: AudioSource.DEFAULT
        set(value) = prefs.edit().putInt("audio_source", value.code).apply()

    /** This phone should be silent while the iPhone has the sound of a call. Also takes effect in a call: its sound begins anew. */
    var silencePhone: Boolean
        get() = prefs.getBoolean("silence_phone", true)
        set(value) {
            if (value == silencePhone) return
            prefs.edit().putBoolean("silence_phone", value).apply()
            if (!value) ask { it.audioCall(null) }
            pump?.close() // whoever opened it opens it again
        }

    /** The display of this phone stays dark in a call that the iPhone has. */
    var darkScreen: Boolean
        get() = prefs.getBoolean("dark_screen", true)
        set(value) {
            if (value == darkScreen) return
            prefs.edit().putBoolean("dark_screen", value).apply()
            if (!value) dark.forget()
        }

    private val screen = AndroidScreen(context, off = ::screenOff)
    val dark = DarkScreen(screen, later = { delayMs, action -> main.postDelayed(action, delayMs) })

    /** Soon or not at all: somebody may have this phone in the hand by then. */
    private fun screenOff() {
        val asked = SystemClock.elapsedRealtime()
        SoundLog.out("screen off")
        ask { if (it.canDarken && SystemClock.elapsedRealtime() - asked < SCREEN_OFF_MS) it.screenOff() }
    }

    @Volatile
    private var pump: AudioPump? = null

    /** A call may be carried soon, so that the silence of this phone begins with the sound. */
    fun prepareAudio() {
        main.post(renewal::interrupt)
        if (session == null) main.post(gone::now) // somebody should know before it is answered
        val live = session?.takeIf { silencePhone } ?: return
        execute {
            try {
                live.client.audioPrepare()
            } catch (_: RemoteError) {
                // It only would have been quicker.
            } catch (_: Exception) {
                live.link.close() // unknown state: reconnect
            }
        }
    }

    /** An iPhone takes a call. Only where its voice has got into a call before: nobody is silenced who could then not be heard at all. */
    fun takeCall() {
        if ((soundSeen?.injection ?: 0) == 0) return
        if (darkScreen && session?.client?.canDarken == true) dark.take()
        if (!silencePhone) return
        val asked = SystemClock.elapsedRealtime()
        ask { it.audioTake(SystemClock.elapsedRealtime() - asked) }
    }

    /** News of that call. */
    fun callChanged(active: Boolean) {
        dark.changed(active)
        ask { it.audioCall(active) }
    }

    /** It is not the iPhone's any more. */
    fun callOver() {
        dark.over()
        ask { it.audioCall(null) }
        for (delay in SILENCE_LOOKS) silence.look(delay)
    }

    private fun ask(request: (ClientSession) -> Unit) {
        val live = session ?: return
        execute {
            try {
                request(live.client)
            } catch (_: RemoteError) {
                // The silence then begins with the sound, as always.
            } catch (_: Exception) {
                live.link.close() // unknown state: reconnect
            }
        }
    }

    /** One at a time: the next starts when the last has told the server to stop. */
    fun openAudio(callbacks: CallAudioPort.Callbacks): AutoCloseable? {
        val live = session ?: return null
        val source = audioSource
        val pump = AudioPump(live.client, source, callbacks, silencePhone, (soundSeen?.injection ?: 0) != 0, SoundLog.meter("app"), onMethod = { noteMethod(source, it) }, startDb = levelDb, onLevel = { levelDb = it }, knobsNow = { PumpKnobs.now() }) { live.link.close() }
        this.pump = pump
        audio.execute(pump)
        for (delay in SILENCE_LOOKS) silence.look(delay)
        return pump
    }

    /** Of this Android version, like [soundSeen]: what the voice of the other party needs where this phone is silent. */
    private var levelDb: Double
        get() = prefs.getFloat("level_$soundKey", 0f).toDouble()
        set(value) = prefs.edit().putFloat("level_$soundKey", value.toFloat()).apply()

    /** Of this Android version only: an update can change what works. */
    private val soundKey get() = "sound_${Build.VERSION.SDK_INT}_${Build.VERSION.INCREMENTAL.hashCode()}"

    /** What the last call with sound used, on this version of Android. */
    val soundSeen: SoundSeen?
        get() = prefs.getString(soundKey, null)?.split(' ')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 }?.let { SoundSeen(it[0], it[1]) }

    private fun noteMethod(source: AudioSource, injection: Int) {
        if (injection != 0) dark.sound()
        noteSound(SoundSeen(source.code, injection))
    }

    private fun noteSound(seen: SoundSeen) {
        if (seen == soundSeen) return
        prefs.edit().putString(soundKey, "${seen.capture} ${seen.injection}").apply()
        main.post { publish() }
    }

    // --- Attach (binder thread) ---

    fun attach(callingUid: Int, tokenId: ByteArray?): Bundle {
        val task = FutureTask { attachOnMain(callingUid, tokenId) }
        main.post(task)
        return try {
            task.get(3, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            task.cancel(false)
            bundle(Attach.Result.LATER)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause as? SecurityException ?: IllegalStateException("attach failed")
        }
    }

    private fun attachOnMain(callingUid: Int, tokenId: ByteArray?): Bundle {
        val token = TokenStore.get(File(context.noBackupFilesDir, "server"))
        val decision = Attach.decide(
            callingUid = callingUid,
            wanted = wanted || supervisor.state == Supervisor.State.STOPPING,
            accepting = supervisor.acceptsAttach,
            busy = session != null || handshaking,
            enrolling = SystemClock.elapsedRealtime() < enrollUntil,
            tokenId = tokenId,
            ourTokenId = Attach.tokenId(token),
        )
        if (supervisor.state == Supervisor.State.STOPPING && session == null) {
            AdbLog.i("server attach: told to stop")
            supervisor.onStopped()
            return bundle(Attach.Result.STOP)
        }
        if (decision.result != Attach.Result.OK) {
            AdbLog.i("server attach: ${decision.result}")
            return bundle(decision.result)
        }
        val (ours, theirs) = ParcelFileDescriptor.createSocketPair()
        handshaking = true
        if (decision.sendToken) enrollUntil = 0 // one use
        execute { handshake(ours, theirs, token) }
        return bundle(Attach.Result.OK).apply {
            putParcelable(Attach.KEY_SOCKET, theirs)
            if (decision.sendToken) putByteArray(Attach.KEY_TOKEN, token)
        }
    }

    private fun bundle(result: Attach.Result) = Bundle().apply { putString(Attach.KEY_RESULT, result.name) }

    private fun handshake(ours: ParcelFileDescriptor, theirs: ParcelFileDescriptor, token: ByteArray) {
        val link = LinkFd(ours)
        val client = runCatching { ClientSession.open(FrameIo(link), token) }
        // Our copy of the server's end. While it is open, the server's death would go unnoticed.
        runCatching { theirs.close() }
        client.onFailure {
            link.release()
            AdbLog.e("server handshake failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        main.post {
            handshaking = false
            client.onSuccess { onSession(Live(link, it)) }
        }
    }

    private fun onSession(live: Live) {
        session = live
        enrollUntil = 0
        if (live.client.canDarken) screen.watch(dark)
        AdbLog.i("server session: ready (protocol ${live.client.protocol})")
        Thread({
            live.link.awaitEnd()
            main.post { onEnd(live) }
        }, "server-end").start()
        supervisor.onConnected()
        ping(live)
        askVersion(live)
        renewal.look()
        silence.look()
    }

    private fun askVersion(live: Live) = execute {
        val code = runCatching { live.client.version()["code"] }.getOrNull()
        main.post {
            if (session !== live) return@post
            oldCode.onSession(code?.let { it == ServerCode.of(context.applicationInfo.sourceDir) })
            publish()
        }
    }

    /** The hotspot was switched on, which can take Wi-Fi away, and the helper with it. */
    fun checkAfterSharing() {
        if (wanted && session == null) gone.now()
    }

    /** Wanted, not there, and nobody is trying: try now. */
    fun startForSharing() {
        if (wanted && session == null) {
            door.retry()
            supervisor.onWay()
        }
    }

    private fun ping(live: Live) {
        io.schedule({
            if (session === live) {
                runCatching { live.client.ping() }
                    .onFailure { live.link.close() }
                    .onSuccess { ping(live) }
            }
        }, Wire.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun onEnd(live: Live) {
        if (session !== live) return
        session = null
        oldCode.onEnd()
        screen.unwatch(dark)
        AdbLog.i("server session: ended")
        // After any request that still uses it, on either thread.
        audio.execute { execute { live.link.release() } }
        supervisor.onDisconnected()
    }

    // --- Supervisor effects ---

    override fun timer(delayMs: Long?) {
        main.removeCallbacks(timer)
        if (delayMs != null) main.postDelayed(timer, delayMs)
    }

    override fun launch(replace: Boolean) {
        replacing = replace
        door.ask()
    }

    private var replacing = false

    private fun startThroughAdb() {
        enrollUntil = SystemClock.elapsedRealtime() + ENROLL_MS
        starter = AdbServerStarter(
            context,
            replacing,
            onLaunched = { starter = null; supervisor.onLaunched(it) },
            onFailed = { m, notPaired ->
                starter = null
                if (notPaired) {
                    forgotten = true
                    renewWorld.on = false
                }
                door.onFailed(notPaired)
                supervisor.onLaunchFailed(m, notPaired)
            },
        ).also { it.start() }
    }

    override fun stopServer() {
        val live = session ?: return
        execute {
            val result = runCatching { live.client.stop() }
            live.link.close()
            main.post { if (result.isSuccess) supervisor.onStopped() }
        }
    }

    override fun changed(state: Supervisor.State, detail: String) {
        AdbLog.i("server supervisor: $state: $detail")
        if (state == Supervisor.State.STARTING || state == Supervisor.State.AWAIT_ATTACH) {
            if (!awake.isHeld) awake.acquire(WirelessDoor.DEADLINE_MS)
        } else if (awake.isHeld) {
            awake.release()
        }
        when (state) {
            Supervisor.State.CONNECTED -> {
                forgotten = false
                door.onConnected()
            }
            Supervisor.State.BACKOFF -> door.onFailed(false) // also a server that did not attach
            else -> Unit
        }
        publish(state, detail)
    }

    private fun show(output: String) {
        this.output = output
        publish()
    }

    private fun publish(state: Supervisor.State = current.state, detail: String = current.detail) {
        val block = if (state == Supervisor.State.WAITING) door.block else null
        current = Snapshot(state, detail, output, block, Recovery(phone.consent, phone.memory.did), forgotten, oldCode.old, Renewal(renewWorld.on, renewWorld.renewedMs, renewWorld.failedLast))
        gone.on(if (wanted) state else Supervisor.State.OFF, block, forgotten)
        listeners.toList().forEach { it(current) }
    }

    private fun execute(action: () -> Unit) = try {
        io.execute(action)
    } catch (e: RejectedExecutionException) {
        AdbLog.e("server: executor is down", e)
    }

    companion object {
        private const val ENROLL_MS = 60_000L
        private const val SCREEN_OFF_MS = 1_000L

        /** What was found out about this phone in a call is known so long after it began, or after its end. */
        private val SILENCE_LOOKS = longArrayOf(2_000, 10_000)
        private val RENEW_WORDS = listOf(RenewEngine.OFF, RenewEngine.IN_USE, RenewEngine.UNREADABLE, RenewEngine.UNKNOWN, RenewEngine.TOO_SOON, RenewEngine.REFUSED)

        @Volatile private var instance: ServerLink? = null

        fun get(context: Context): ServerLink = instance ?: synchronized(this) {
            instance ?: ServerLink(context.applicationContext).also { instance = it }
        }
    }
}
