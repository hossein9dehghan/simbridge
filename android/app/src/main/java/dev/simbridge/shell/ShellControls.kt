package dev.simbridge.shell

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.server.AirSetting
import dev.simbridge.server.ControlCommands
import dev.simbridge.server.ControlDevice
import dev.simbridge.server.ControlEngine
import dev.simbridge.server.ControlRecord
import dev.simbridge.server.SimNetwork
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [ControlDevice] with what com.android.shell may use: Android's own commands ([ControlCommands]), and a few hidden methods where there is no
 * command. Logs nothing.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "MissingPermission")
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object ShellControls : ControlDevice {
    private const val LIMIT = 512 * 1024

    /** TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_* */
    private const val BY_USER = 0
    private const val BY_CARRIER = 2
    private val context: Context get() = FakeContext.instance
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }
    private val power by lazy { context.getSystemService(PowerManager::class.java) }
    private val wifi by lazy { context.getSystemService(WifiManager::class.java) }
    private val awake by lazy { power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simbridge:controls").apply { setReferenceCounted(false) } }
    private val file = File("/data/local/tmp/simbridge-controls")

    override val sdk get() = Build.VERSION.SDK_INT

    private val telephony: TelephonyManager
        get() {
            val all = context.getSystemService(TelephonyManager::class.java)
            val data = SubscriptionManager.getDefaultDataSubscriptionId()
            return if (dev.simbridge.link.OldAndroid.validSubscription(data)) all.createForSubscriptionId(data) else all
        }

    override fun read(control: Control): Int? = runCatching {
        when (control) {
            Control.AIRPLANE_MODE -> setting("global", "airplane_mode_on")?.toInt() ?: 0
            Control.MOBILE_DATA -> telephony.isDataEnabled.int
            Control.DATA_SIM -> SubscriptionManager.getDefaultDataSubscriptionId()
            Control.DATA_ROAMING -> telephony.isDataRoamingEnabled.int
            Control.WIFI -> wifi.isWifiEnabled.int
            Control.DO_NOT_DISTURB -> ((setting("global", "zen_mode")?.toInt() ?: 0) != 0).int
            Control.SOUND_MODE -> runCatching { AudioManager::class.java.getMethod("getRingerModeInternal").invoke(audio) as Int }.getOrElse { audio.ringerMode }
            Control.RING_VOLUME -> audio.getStreamVolume(AudioManager.STREAM_RING)
            Control.BATTERY_SAVER -> power.isPowerSaveMode.int
            Control.LOCATION -> ((setting("secure", "location_mode")?.toInt() ?: 0) != 0).int
            Control.SCREEN -> power.isInteractive.int
            else -> null
        }
    }.getOrNull()

    // ------------------------------------------------------------ the networks that a SIM may use

    private fun slot(control: Control) = ControlsPort.NETWORK_MODES.indexOf(control)

    private fun subscription(control: Control): Int? =
        context.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfoForSimSlotIndex(slot(control))?.subscriptionId

    private fun telephony(subscription: Int) = context.getSystemService(TelephonyManager::class.java).createForSubscriptionId(subscription)

    private fun allowed(of: TelephonyManager, reason: Int) = TelephonyManager::class.java.getMethod("getAllowedNetworkTypesForReason", Int::class.java).invoke(of, reason) as Long

    override fun network(control: Control): SimNetwork? = runCatching {
        val subscription = subscription(control) ?: return null
        val telephony = telephony(subscription)
        val phone = TelephonyManager::class.java.getMethod("getSupportedRadioAccessFamily").invoke(telephony) as Long
        if (sdk < 31) return SimNetwork(subscription, TelephonyManager::class.java.getMethod("getPreferredNetworkTypeBitmask").invoke(telephony) as Long, phone)
        val carrier = runCatching { allowed(telephony, BY_CARRIER) }.getOrDefault(-1L)
        SimNetwork(subscription, allowed(telephony, BY_USER), if (phone and carrier != 0L) phone and carrier else phone)
    }.getOrNull()

    override val networkWays get() = if (sdk < 31) 1 else 2

    override fun allowNetworks(control: Control, way: Int, subscription: Int, allowed: Long) {
        val telephony = telephony(subscription)
        when {
            way > 0 -> run(ControlCommands.allowNetworks(slot(control), allowed))
            sdk < 31 -> unwrapped { TelephonyManager::class.java.getMethod("setPreferredNetworkTypeBitmask", Long::class.java).invoke(telephony, allowed) }
            else -> unwrapped { TelephonyManager::class.java.getMethod("setAllowedNetworkTypesForReason", Int::class.java, Long::class.java).invoke(telephony, BY_USER, allowed) }
        }
    }

    override fun inService(control: Control): Boolean? = runCatching {
        val state = telephony(subscription(control) ?: return null).serviceState ?: return null
        when (state.state) {
            ServiceState.STATE_IN_SERVICE -> true
            ServiceState.STATE_POWER_OFF -> null
            // Only data is a network too.
            else -> runCatching { ServiceState::class.java.getMethod("getDataRegistrationState").invoke(state) == ServiceState.STATE_IN_SERVICE }.getOrDefault(false)
        }
    }.getOrNull()

    // ------------------------------------------------------------ ways

    override fun ways(control: Control, value: Int) = ControlCommands.of(control, value).size + methods(control, value).size

    override fun write(control: Control, way: Int, value: Int) {
        val commands = ControlCommands.of(control, value)
        if (way < commands.size) run(commands[way]) else unwrapped(methods(control, value)[way - commands.size])
    }

    /** After the commands; where there is none, the only ones. */
    private fun methods(control: Control, value: Int): List<() -> Unit> = when (control) {
        Control.AIRPLANE_MODE -> listOf {
            ConnectivityManager::class.java.getMethod("setAirplaneMode", Boolean::class.java).invoke(context.getSystemService(ConnectivityManager::class.java), value != 0)
        }
        Control.MOBILE_DATA -> listOf { dataOn(telephony, value != 0) }
        Control.DATA_SIM -> listOf({ useForData { viaManager(value) } }, { useForData { viaService(value) } })
        Control.DATA_ROAMING -> listOf { TelephonyManager::class.java.getMethod("setDataRoamingEnabled", Boolean::class.java).invoke(telephony, value != 0) }
        Control.SOUND_MODE -> listOf(
            // Android's outer one switches "Do not disturb" on with silent.
            { AudioManager::class.java.getMethod("setRingerModeInternal", Int::class.java).invoke(audio, value) },
            { audio.ringerMode = value },
        )
        Control.RING_VOLUME -> listOf { audio.setStreamVolume(AudioManager.STREAM_RING, value, 0) }
        Control.SCREEN -> if (value == 0) listOf { ShellScreen.off() } else emptyList() // never switched on
        else -> emptyList()
    }

    private fun dataOn(of: TelephonyManager, on: Boolean) {
        TelephonyManager::class.java.getMethod("setDataEnabled", Boolean::class.java).invoke(of, on)
    }

    /** As Android's settings do it: mobile data stays on, or off, with the other SIM. */
    private fun useForData(change: () -> Unit) {
        val before = telephony
        val on = before.isDataEnabled
        change()
        for (wait in 1..20) {
            if (telephony.isDataEnabled == on) break
            runCatching { dataOn(telephony, on) }
            SystemClock.sleep(100)
        }
    }

    private fun viaManager(subscription: Int) {
        SubscriptionManager::class.java.getMethod("setDefaultDataSubId", Int::class.java).invoke(context.getSystemService(SubscriptionManager::class.java), subscription)
    }

    private fun viaService(subscription: Int) {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "isub") as IBinder? ?: throw IOException("no isub service")
        val service = Class.forName("com.android.internal.telephony.ISub\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        Class.forName("com.android.internal.telephony.ISub").getMethod("setDefaultDataSubId", Int::class.java).invoke(service, subscription)
    }

    private fun unwrapped(action: () -> Unit) = try {
        action()
    } catch (e: InvocationTargetException) {
        throw e.cause ?: e
    }

    override fun inCall() = audio.mode != AudioManager.MODE_NORMAL || EmergencyCall.now()
    override fun phoneCall() = inCall() && audio.mode != AudioManager.MODE_IN_COMMUNICATION
    override fun emergency() = EmergencyCall.now()
    override fun usbDebugging() = setting("global", "adb_enabled") == "1"
    override fun bluetoothOn() = runCatching { ControlCommands.bluetoothOn(bluetoothDump()) }.getOrNull()
    fun bluetoothDump() = run(listOf("/system/bin/dumpsys", "bluetooth_manager"))

    override fun turnBluetoothOn() {
        for (command in ControlCommands.BLUETOOTH_ON) if (runCatching { run(command) }.isSuccess) return
    }

    override fun setting(setting: AirSetting) = setting(setting.table, setting.key)

    private fun setting(table: String, key: String): String? = run(ControlCommands.get(table, key)).trim().takeIf { it != "null" }

    override fun put(setting: AirSetting, value: String?) {
        run(if (value == null) ControlCommands.delete(setting.table, setting.key) else ControlCommands.put(setting.table, setting.key, value))
    }

    override fun save(record: ControlRecord) {
        if (record.isEmpty) {
            file.delete()
            return
        }
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { // 0600: umask
            it.write(record.encode(AudioGuardMain.bootId()).toByteArray())
            it.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("cannot replace file")
    }

    override fun load(): Pair<ControlRecord, Boolean>? =
        runCatching { ControlRecord.decode(file.readText()) }.getOrNull()?.let { (record, boot) -> record to (boot == AudioGuardMain.bootId()) }

    override fun hold(ms: Long) {
        runCatching { awake.acquire(ms) }
    }

    /** Throws when the command failed or says that it was refused. */
    private fun run(command: List<String>): String {
        val p = ProcessBuilder(command).redirectErrorStream(true).redirectInput(File("/dev/null")).start()
        val out = ByteArrayOutputStream()
        val reader = Thread({
            runCatching {
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = p.inputStream.read(buffer)
                    if (n < 0) break
                    synchronized(out) { if (out.size() < LIMIT) out.write(buffer, 0, n) }
                }
            }
        }, "controls-read").apply { isDaemon = true; start() }
        val ended = p.waitFor(COMMAND_S, TimeUnit.SECONDS)
        if (!ended) p.destroyForcibly()
        reader.join(1_000)
        val text = synchronized(out) { out.toString("UTF-8") }
        if (text.contains("SecurityException") || text.contains("Security exception") || text.contains("Permission denied")) throw SecurityException(command[1])
        if (!ended || p.exitValue() != 0) throw IOException(command[1])
        return text
    }

    private const val COMMAND_S = 5L
    private val Boolean.int get() = if (this) 1 else 0

    private val engine by lazy {
        val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, "controls").apply { isDaemon = true } }
        ControlEngine(
            this, later = { ms, action -> thread.schedule({ runCatching(action) }, ms, TimeUnit.MILLISECONDS) }, nowMs = SystemClock::elapsedRealtime, pause = SystemClock::sleep,
        )
    }
    private var used = false

    /** Nothing of Android is touched before the first wish. */
    @Synchronized
    fun engine(): ControlEngine {
        if (!used) {
            used = true
            if (file.exists()) engine.recover()
        }
        return engine
    }

    /** An earlier server, or the last start of the phone, left something. */
    fun recover() {
        if (file.exists()) engine()
    }

    val busy: Boolean get() = used && engine.busy

    /** The user stops the server, or the app is gone. */
    fun end() {
        if (file.exists()) engine().end()
    }
}
