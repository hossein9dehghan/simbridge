package dev.simbridge.link

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.block.BlockBook
import dev.simbridge.link.block.ScreeningService
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.checkup.CheckupPort
import dev.simbridge.link.checkup.ReportPort
import dev.simbridge.link.checkup.SoundTestPort
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.link.device.CallAudioState
import dev.simbridge.link.files.FileCenter
import dev.simbridge.link.history.ConnectionHistory
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.mirror.MirrorDesk
import dev.simbridge.link.mirror.MirrorService
import dev.simbridge.link.mirror.MirrorSettings
import dev.simbridge.link.power.BroadcastWork
import dev.simbridge.link.power.during
import dev.simbridge.link.rows.AndroidRows
import dev.simbridge.link.rows.RowsPort
import dev.simbridge.link.scheduled.mayBeExact
import dev.simbridge.link.sharing.SharingPort
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.PairedPhone
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.v1.BlockState
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/**
 * The app's entry point to the link. Methods marked "blocking" touch the Keystore or the disk: call them off the main
 * thread.
 */
object SimBridgeLink {
    /** Set by the app in `Application.onCreate`, so that it is also there when a broadcast starts the process. */
    @Volatile
    var callAudio: CallAudioState = CallAudioState { "not implemented" }

    /** Set by the app like [callAudio]: the sound of calls. Asked for only while [callAudio] is ready. */
    @Volatile
    var callAudioPort: CallAudioPort? = null

    /** Set by the app like [callAudio]: the Wi-Fi hotspot of this phone. */
    @Volatile
    var sharing: SharingPort? = null

    /** Set by the app like [callAudio]: what is missing on this phone. */
    @Volatile
    var checkup: CheckupPort? = null

    /** Set by the app like [callAudio]: the settings that an iPhone may change. */
    @Volatile
    var controls: ControlsPort? = null

    /** Set by the app like [callAudio]: whether an iPhone may mark messages read and delete messages and calls. */
    @Volatile
    var rows: RowsPort? = null

    /** Set by the app like [callAudio]: the test of a call's sound. */
    @Volatile
    var soundTest: SoundTestPort? = null

    /** Set by the app like [callAudio]: what this phone says to a problem report. */
    @Volatile
    var report: ReportPort? = null

    /** Set by the app like [callAudio]: gets the lines of SoundMeter. */
    @Volatile
    var soundNumbers: ((String) -> Unit)? = null

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "simbridge-link").apply { isDaemon = true } }

    @SuppressLint("StaticFieldLeak") // holds the application context only
    private var runtime: LinkRuntime? = null

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var power: LinkPower? = null
    private val powerLock = Any()

    private val states = LinkStates { action -> Handler(Looper.getMainLooper()).post(action) }

    val state: LinkState get() = states.current

    /** [listener] gets every later change, on the main thread. */
    fun listen(listener: (LinkState) -> Unit) = states.listen(listener)

    fun unlisten(listener: (LinkState) -> Unit) = states.unlisten(listener)

    /** Turns the link on (again), also for later starts of the process. Call while the app is in the foreground. */
    @SuppressLint("ApplySharedPref")
    fun enable(context: Context) {
        prefs(context).edit().putBoolean(ENABLED, true).commit()
        context.startForegroundService(Intent(context, LinkService::class.java))
    }

    @SuppressLint("ApplySharedPref")
    fun disable(context: Context) {
        prefs(context).edit().putBoolean(ENABLED, false).commit() // a stop must not be lost with the process
        context.stopService(Intent(context, LinkService::class.java))
        stopTransports() // they may run without the service
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(ENABLED, false)

    // ------------------------------------------------------------ staying alive

    /** Whether the phone may be asked, or was asked, to let the link run while it sleeps. */
    fun batteryState(context: Context): BatteryState = BatteryExemption.state(context)

    /** For startActivity, after the reason was shown: Android's own question. Remembers that it was asked. */
    fun askBatteryExemption(context: Context): Intent = BatteryExemption.ask(context)

    /** For startActivity: Android's list of exempted apps, for somebody who said no. */
    fun batterySettings(): Intent = BatteryExemption.settings()

    /** The user restricted the app's battery use: Android lets nothing of it run in the background. */
    fun isBackgroundRestricted(context: Context): Boolean = Build.VERSION.SDK_INT >= 28 && context.getSystemService(ActivityManager::class.java).isBackgroundRestricted

    /** For the history: the helper's pairing was renewed. */
    fun noteKeyRenewed(context: Context) = power(context).history.add(LinkEvent.KEY_RENEWED)

    /** Blocking. The last connection events, the oldest first. Times and kinds only. */
    fun history(context: Context): List<HistoryEntry> = power(context).history.entries()

    /** Blocking. The same as text, to be shared by the user. Never shared by the app itself. */
    fun historyText(context: Context): String = ConnectionHistory.text(history(context))

    /** Blocking. The content of a new pairing QR; earlier ones stop working. Never log it. */
    fun openPairing(context: Context): PairUrl = runtime(context).openPairing()

    /** Blocking. Call when the QR screen is left. */
    fun closePairing(context: Context) = runtime(context).secrets.close()

    /** Blocking. Null while the QR is valid, otherwise why it is not (USED = a phone was paired). */
    fun pairingEnded(context: Context): PairingSecrets.Ended? = runtime(context).secrets.endedBecause()

    /** Blocking. */
    fun pairedPhones(context: Context): List<PairedPhone> = runtime(context).paired.list()

    /** Blocking. Ends the phone's sessions and forgets its key. */
    fun unpair(context: Context, phone: PairedPhone) = runtime(context).unpair(phone.staticKey)

    /** Call after the user granted a runtime permission. */
    fun onPermissionsChanged(context: Context) = onWorker(context) { it.onPermissionsChanged() }

    /** Call when [callAudio] may answer differently now. Does not start anything. */
    fun onCallAudioChanged() = worker.execute { started()?.hub?.onDeviceChanged() }

    /** Call when [sharing] may answer differently now. Does not start anything. */
    fun onSharingChanged() = worker.execute { started()?.hub?.onSharingChanged() }

    /** Call when [checkup] may answer differently now. Does not start anything. */
    fun onCheckupChanged() = worker.execute { started()?.onCheckupChanged() }

    /** Call when [controls] may answer differently now. Does not start anything. */
    fun onControlsChanged() = worker.execute { started()?.onControlsChanged() }

    /** Call when [rows] may answer differently now. Does not start anything. */
    fun onRowsChanged() = worker.execute { started()?.onRowsChanged() }

    /** Android lets this app write messages: an app-op, which the shell server sets. */
    fun mayWriteMessages(context: Context): Boolean = AndroidRows.mayWriteMessages(context)

    /** The user opened the app or touched what rings: nobody looks for this phone any more. Does not start anything. */
    fun phoneInHand() = worker.execute { started()?.phoneInHand() }

    /** The user wants the call that an iPhone has the sound of on this phone. Does not start anything. */
    fun continueHere() = worker.execute { started()?.continueHere() }

    // ------------------------------------------------------------ files, blocking, notifications

    /** The user of this phone answers: may the iPhone send this file? Does not start anything. */
    fun answerFile(phone: String, id: String, yes: Boolean) = files { it.answer(phone, id, yes) }

    fun cancelFile(phone: String, id: String) = files { it.cancel(phone, id) }

    /** Off the list; it is over. */
    fun dismissFile(phone: String, id: String) = files { it.dismiss(phone, id) }

    /** Files of paired iPhones come without a question. Off until the user wants it. */
    fun acceptsAllFiles(context: Context): Boolean = prefs(context).getBoolean(ALL_FILES, false)

    fun acceptAllFiles(context: Context, on: Boolean) = prefs(context).edit().putBoolean(ALL_FILES, on).apply()

    enum class Sent { OK, TOO_LARGE, TOO_MANY, UNREADABLE }

    /** Blocking, and long for large files: copies what [uri] holds, which must stay readable meanwhile, for the iPhone [phone]. */
    fun sendFile(context: Context, phone: String, uri: Uri): Sent {
        val app = context.applicationContext
        val runtime = runtime(app)
        val done = CompletableFuture<Sent>()
        runtime.onFiles {
            val result = try {
                val (name, type) = describe(app, uri)
                app.contentResolver.openInputStream(uri)?.use { Sent.valueOf(runtime.files.send(phone, name, type, it).name) } ?: Sent.UNREADABLE
            } catch (_: Exception) {
                Sent.UNREADABLE // whatever another app's provider throws
            }
            done.complete(result)
        }
        return done.get()
    }

    private fun describe(context: Context, uri: Uri): Pair<String, String> {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        return (name ?: uri.lastPathSegment ?: "file") to context.contentResolver.getType(uri).orEmpty()
    }

    internal fun files(action: (FileCenter) -> Unit) = worker.execute {
        val runtime = started() ?: return@execute
        runtime.onFiles { action(runtime.files) }
    }

    internal fun blocks(context: Context) = BlockBook(AtomicTextFile(File(File(context.noBackupFilesDir, "simbridge_link"), "blocks")))

    enum class Screening { ACTIVE, NOT_ALLOWED, NOT_AVAILABLE }

    /** Whether Android asks SimBridge about incoming calls. */
    fun screening(context: Context): Screening = when (ScreeningService.state(context)) {
        BlockState.Screening.ACTIVE -> Screening.ACTIVE
        BlockState.Screening.NOT_ALLOWED -> Screening.NOT_ALLOWED
        else -> Screening.NOT_AVAILABLE
    }

    /** For startActivityForResult: Android's own question. */
    fun askScreening(context: Context): Intent? = if (Build.VERSION.SDK_INT < 29) null else context.getSystemService(RoleManager::class.java)?.takeIf { it.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) }?.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)

    fun onScreeningChanged() = worker.execute { started()?.onScreeningChanged() }

    /** Exact times for scheduled messages. */
    fun exactAlarms(context: Context): Boolean = mayBeExact(context.getSystemService(AlarmManager::class.java))

    /** For startActivity: where the user allows them, if they have to be allowed. */
    @SuppressLint("InlinedApi") // opened only where [exactAlarms] is false
    fun exactAlarmSettings(context: Context): Intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))

    /** Android's "notification access" is there. */
    fun mirrorAllowed(context: Context): Boolean = MirrorService.allowed(context)

    /** For startActivity: where the user gives it. */
    fun mirrorSettings(context: Context): Intent =
        if (Build.VERSION.SDK_INT < 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        else Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, MirrorService.component(context).flattenToString())

    fun mirrorOn(context: Context): Boolean = MirrorSettings(context).on
    fun mirrorApps(context: Context): Set<String> = MirrorSettings(context).apps
    fun mirrorCodes(context: Context): Set<String> = MirrorSettings(context).codes

    fun setMirror(context: Context, on: Boolean) = mirrorChoice(context) { it.on = on }
    fun mirrorApp(context: Context, app: String, on: Boolean) = mirrorChoice(context) { it.choose(app, on) }
    fun mirrorCodes(context: Context, app: String, on: Boolean) = mirrorChoice(context) { it.allowCodes(app, on) }

    private fun mirrorChoice(context: Context, change: (MirrorSettings) -> Unit) {
        change(MirrorSettings(context))
        MirrorService.onChoice(context.applicationContext)
    }

    /** Only while the link is on: otherwise nobody is there to be told. */
    internal fun mirror(context: Context, action: (MirrorDesk) -> Unit) {
        val app = context.applicationContext
        if (isEnabled(app)) onWorker(app) { it.onMirror(action) }
    }

    // ------------------------------------------------------------ service and receivers

    /** Also when they run already: then whatever should run and does not is started. */
    internal fun startTransports(context: Context) = onWorker(context) { if (isEnabled(context)) it.start() }

    internal fun stopTransports() = worker.execute {
        try {
            started()?.stop()
        } catch (_: Exception) {
            // What could be closed is closed.
        }
    }

    /**
     * Something happened that the link is for: run, and in the foreground if Android allows it now. Where it does not (a
     * call without the battery exemption), the link runs for as long as Android keeps the process.
     */
    private fun ensureRunning(context: Context) {
        try {
            context.startForegroundService(Intent(context, LinkService::class.java))
        } catch (_: RuntimeException) {
            // ForegroundServiceStartNotAllowedException
        }
        startTransports(context)
    }

    /** Receiving an SMS allows a foreground service start from the background. [done] is called once. */
    internal fun onSmsBroadcast(context: Context, done: () -> Unit) = onBroadcast(context, done) { hub, end -> hub.onSmsBroadcast(end) }

    internal fun onPhoneState(context: Context, done: () -> Unit) = onBroadcast(context, done) { hub, end -> hub.stayAwake(CALL_AWAKE_MS, end) }

    /** The CPU stays awake from the broadcast's first moment until [action] has called its second argument. */
    private fun onBroadcast(context: Context, done: () -> Unit, action: (LinkHub, () -> Unit) -> Unit) {
        val app = context.applicationContext
        val awake = power(app).awake
        awake.during {
            if (!isEnabled(app)) return done()
            ensureRunning(app) // before the work, on the same worker
            BroadcastWork(awake, worker).begin(done) { end -> action(runtime(app).hub, end) }
        }
    }

    /** A scheduled message is due. [done] is called once. */
    internal fun onSendAlarm(context: Context, done: () -> Unit) = onBroadcast(context, done) { hub, end ->
        started()?.onSendTime()
        hub.stayAwake(SEND_AWAKE_MS, end)
    }

    /** Android wants to show us a call: be there for it, if the link is on. */
    internal fun onCall(context: Context) {
        val app = context.applicationContext
        if (isEnabled(app)) ensureRunning(app)
    }

    internal fun withCalls(context: Context, action: (CallCenter) -> Unit) {
        val app = context.applicationContext
        if (isEnabled(app)) withHub(app, {}) { it.onCalls(action) }
    }

    /** Runs [action] and then always [done]. */
    internal fun withHub(context: Context, done: () -> Unit, action: (LinkHub) -> Unit) {
        val hold = power(context).awake.begin()
        worker.execute {
            try {
                action(runtime(context).hub)
            } catch (_: Exception) {
                // Nothing to do: results are only status, and the message provider keeps the messages.
            }
            try {
                done()
            } finally {
                hold.close()
            }
        }
    }

    private fun onWorker(context: Context, action: (LinkRuntime) -> Unit) {
        val hold = power(context).awake.begin()
        worker.execute {
            try {
                action(runtime(context))
            } catch (_: Exception) {
                // For example a Keystore error: nothing is replaced or lost, the next call tries again.
                states.update { if (it.phase == LinkState.Phase.ON) it else it.copy(phase = LinkState.Phase.FAILED) }
            } finally {
                hold.close()
            }
        }
    }

    /** Not [runtime]'s lock, which may be held while the Keystore is waited for. */
    private fun power(context: Context): LinkPower = power ?: synchronized(powerLock) {
        power ?: LinkPower(context.applicationContext).also { power = it }
    }

    @Synchronized
    private fun started(): LinkRuntime? = runtime

    @Synchronized
    private fun runtime(context: Context): LinkRuntime =
        runtime ?: LinkRuntime(context.applicationContext, CallAudioState { callAudio.unavailableReason() }, { callAudioPort }, { sharing }, { checkup }, { controls }, { rows }, states, power(context)).also { runtime = it }

    internal fun prefs(context: Context) = context.getSharedPreferences("simbridge_link", Context.MODE_PRIVATE)

    private const val ENABLED = "enabled"
    private const val ALL_FILES = "all_files"

    /** Until a message is with the modem and its result may have come. */
    private const val SEND_AWAKE_MS = 5_000L

    /** Enough for the lines to report a call and for the iPhone to come back; a broadcast may take 10 s. */
    private const val CALL_AWAKE_MS = 5_000L
}
