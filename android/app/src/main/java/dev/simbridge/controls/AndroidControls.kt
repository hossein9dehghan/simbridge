package dev.simbridge.controls

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.view.KeyEvent
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import dev.simbridge.server.ControlReport
import dev.simbridge.server.ControlRequests
import dev.simbridge.server.ServerLink

/** [ControlCenter] on the real phone. Logs nothing. */
internal class AndroidControls private constructor(private val context: Context) : ControlCenter.World {
    private val main = Handler(Looper.getMainLooper())
    private val server = ServerLink.get(context)
    private val prefs = context.getSharedPreferences("controls", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val camera = context.getSystemService(CameraManager::class.java)
    private val awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simbridge:controls").apply { setReferenceCounted(false) }
    private val listeners = LinkedHashSet<() -> Unit>()

    /** For the iPhones, set once by the app. Any thread. */
    @Volatile var onChanged: () -> Unit = {}

    val control = ControlCenter(this)

    private fun start() {
        var was = false
        server.listen {
            val now = helper
            if (now != was) {
                was = now
                control.onHint()
            }
        }
    }

    /** Main thread. */
    fun listen(listener: () -> Unit) {
        listeners += listener
    }

    fun unlisten(listener: () -> Unit) {
        listeners -= listener
    }

    override var allowed: Boolean
        get() = prefs.getBoolean("allowed", false)
        set(value) = prefs.edit().putBoolean("allowed", value).apply()

    override val helper: Boolean get() = server.canControl

    override fun ask(request: (ControlRequests) -> ControlReport, then: (ControlReport?) -> Unit) = server.control(request, then)

    // ------------------------------------------------------------ values

    private val hasTelephony = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    private val telephony: TelephonyManager
        get() {
            val all = context.getSystemService(TelephonyManager::class.java)
            val data = SubscriptionManager.getDefaultDataSubscriptionId()
            return if (dev.simbridge.link.OldAndroid.validSubscription(data)) all.createForSubscriptionId(data) else all
        }

    override fun read(control: Control): ControlCenter.Reading? = when (control) {
        Control.AIRPLANE_MODE -> telephonic { global("airplane_mode_on") }
        Control.REFRESH_NETWORK -> telephonic { null }
        Control.MOBILE_DATA -> telephonic { telephony.isDataEnabled.int }
        Control.DATA_SIM -> if (sims() < 2) null else telephonic { SubscriptionManager.getDefaultDataSubscriptionId().takeIf { it > 0 } }
        Control.DATA_ROAMING -> telephonic { if (Build.VERSION.SDK_INT >= 29) telephony.isDataRoamingEnabled.int else global("data_roaming") } // the setting before Android 10
        Control.WIFI -> wifi()
        Control.DO_NOT_DISTURB -> reading {
            when (context.getSystemService(NotificationManager::class.java).currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_ALL -> 0
                NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> null
                else -> 1
            }
        }
        // Android's inner one: the outer one says silent while "Do not disturb" is on.
        Control.SOUND_MODE -> if (audio.isVolumeFixed) null else reading { global("mode_ringer") ?: audio.ringerMode }
        Control.RING_VOLUME -> if (audio.isVolumeFixed) null else ControlCenter.Reading(audio.getStreamVolume(AudioManager.STREAM_RING), audio.getStreamMaxVolume(AudioManager.STREAM_RING))
        Control.FLASHLIGHT -> if (flash == null) null else ControlCenter.Reading(torch?.int)
        Control.BATTERY_SAVER -> power.isPowerSaveMode.int.let { ControlCenter.Reading(it, reason = if (it == 0 && charging()) Reason.CHARGING else Reason.REASON_UNSPECIFIED) }
        Control.LOCATION -> reading { dev.simbridge.link.OldAndroid.locationOn(context).int }
        Control.SCREEN -> reading { power.isInteractive.int }
        in ControlsPort.NETWORK_MODES -> if (hasSim(ControlsPort.NETWORK_MODES.indexOf(control))) telephonic { null } else null // the server reads it
        Control.MEDIA -> reading { audio.isMusicActive.int }
        Control.RESTART -> ControlCenter.Reading(null)
        else -> null
    }

    private fun reading(value: () -> Int?) = ControlCenter.Reading(runCatching(value).getOrNull())
    private fun telephonic(value: () -> Int?) = if (hasTelephony) reading(value) else null

    private fun wifi(): ControlCenter.Reading? {
        val wifi = context.getSystemService(WifiManager::class.java) ?: return null
        val on = wifi.isWifiEnabled
        // The shell server would end with Wi-Fi, and nothing could switch it on again.
        return ControlCenter.Reading(on.int, reason = if (on && global("adb_enabled") != 1) Reason.NEEDS_USB_DEBUGGING else Reason.REASON_UNSPECIFIED)
    }

    private fun global(name: String): Int? = runCatching { Settings.Global.getInt(context.contentResolver, name) }.getOrNull()

    private fun sims(): Int = runCatching {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) 0
        else context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().size
    }.getOrDefault(0)

    private fun hasSim(slot: Int): Boolean = runCatching {
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfoForSimSlotIndex(slot) != null
    }.getOrDefault(false)

    private fun charging() = (context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    /** The camera with the light. */
    private val flash: String? by lazy {
        runCatching { camera.cameraIdList.firstOrNull { camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } }.getOrNull()
    }

    @Volatile private var torch: Boolean? = null

    // ------------------------------------------------------------ what the app may change itself

    override fun own(control: Control, value: Int): Boolean = runCatching {
        when (control) {
            Control.FLASHLIGHT -> camera.setTorchMode(checkNotNull(flash), value != 0)
            Control.RING_VOLUME -> audio.setStreamVolume(AudioManager.STREAM_RING, value, 0)
            Control.SOUND_MODE -> {
                if (value == AudioManager.RINGER_MODE_SILENT) return false // it would switch "Do not disturb" on
                audio.ringerMode = value
            }
            Control.MEDIA -> {
                val key = when (value) {
                    1 -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    2 -> KeyEvent.KEYCODE_MEDIA_NEXT
                    else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                }
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(action, key))
            }
            else -> return false
        }
    }.isSuccess

    // ------------------------------------------------------------ what changes

    private var watching = false
    private val hints = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = control.onHint()
    }
    private val settings = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = control.onHint()
    }
    private val light = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId != flash) return
            torch = enabled
            control.onHint()
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId != flash) return
            torch = null
            control.onHint()
        }
    }

    override fun watch(on: Boolean) {
        main.post {
            if (on == watching) return@post
            watching = on
            if (on) listenToAndroid() else deaf()
        }
    }

    private fun listenToAndroid() {
        val filter = IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED).apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(VOLUME_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(LocationManager.MODE_CHANGED_ACTION)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(DATA_SIM_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(hints, filter, Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(hints, filter)
        for (name in listOf("mobile_data", "data_roaming", "mode_ringer", "adb_enabled", "airplane_mode_on")) {
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor(name), true, settings)
        }
        for (sim in subscriptions()) for (name in listOf("mobile_data", "data_roaming")) { // of one SIM, with its number behind the name
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor("$name$sim"), false, settings)
        }
        if (flash != null) camera.registerTorchCallback(light, main)
    }

    private fun subscriptions(): List<Int> = runCatching {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) emptyList()
        else context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }
    }.getOrDefault(emptyList())

    private fun deaf() {
        context.unregisterReceiver(hints)
        context.contentResolver.unregisterContentObserver(settings)
        camera?.unregisterTorchCallback(light)
        torch = null
    }

    override fun later(delayMs: Long, action: () -> Unit) {
        main.postDelayed(action, delayMs)
    }

    override fun alarm(atMs: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = PendingIntent.getBroadcast(context, 0, Intent(context, ControlsTimer::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (atMs == null) alarms.cancel(intent) else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atMs, intent)
    }

    override fun hold(on: Boolean) {
        if (on) awake.acquire(HOLD_MS) else if (awake.isHeld) awake.release()
    }

    override fun changed() {
        onChanged()
        main.post { listeners.toList().forEach { it() } }
    }

    override fun nowMs() = SystemClock.elapsedRealtime()
    override fun wallMs() = System.currentTimeMillis()

    private val Boolean.int get() = if (this) 1 else 0

    companion object {
        private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val DATA_SIM_CHANGED = "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"
        private const val HOLD_MS = 75_000L

        @Volatile private var instance: AndroidControls? = null

        /** Main thread for the first time. */
        fun get(context: Context): AndroidControls = instance ?: synchronized(this) {
            instance ?: AndroidControls(context.applicationContext).also {
                instance = it
                it.start()
            }
        }
    }
}

/** It may be time to take something back. Only our own PendingIntent reaches it, and nothing of it is read. */
class ControlsTimer : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AndroidControls.get(context).control.onAlarm()
}
