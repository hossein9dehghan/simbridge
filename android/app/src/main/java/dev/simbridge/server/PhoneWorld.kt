package dev.simbridge.server

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import dev.simbridge.adb.AdbLog
import java.net.Inet4Address
import java.security.MessageDigest

/**
 * What [WirelessDoor] needs from Android. Main thread only. While [start]ed it listens to Wi-Fi and to one setting; nothing is
 * polled. This is the only place of the app that writes a system setting, and it writes only `adb_wifi_enabled`.
 */
internal class PhoneWorld(
    private val context: Context,
    private val main: Handler,
    private val onTimer: () -> Unit,
    private val onWifi: (WirelessDoor.Wifi?) -> Unit,
    private val onSetting: () -> Unit,
    private val onShutdown: () -> Unit,
    private val onMemory: () -> Unit,
) : WirelessDoor.World {
    private val prefs = context.getSharedPreferences("recovery", Context.MODE_PRIVATE)
    private val timer = Runnable { onTimer() }
    private val networks = LinkedHashMap<Network, String>()
    private var started = false

    /** The user wants the permission to be used. Not asked again after "off". */
    var consent: Boolean
        get() = prefs.getBoolean(CONSENT, false)
        @SuppressLint("ApplySharedPref") // a "no" must not be lost with the process
        set(value) {
            prefs.edit().putBoolean(CONSENT, value).commit()
        }

    val permitted: Boolean
        get() = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    override val mayWrite: Boolean get() = consent && permitted
    override val wireless: Boolean? get() = setting(WIRELESS)
    override val developer: Boolean? get() = setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
    override val usb: Boolean? get() = setting(Settings.Global.ADB_ENABLED)
    override val boot: Int get() = bootCount(context)

    override var memory: DoorMemory = DoorPrefs.read(prefs)
        set(value) {
            field = value
            DoorPrefs.write(prefs, value)
            onMemory()
        }

    override fun now(): Long = SystemClock.uptimeMillis()

    override fun timer(delayMs: Long?) {
        main.removeCallbacks(timer)
        if (delayMs != null) main.postDelayed(timer, delayMs)
    }

    override fun write(on: Boolean): Boolean {
        if (!permitted || (on && !consent)) return false
        return try {
            Settings.Global.putInt(context.contentResolver, WIRELESS, if (on) 1 else 0).also { AdbLog.i("Wireless debugging: switched ${if (on) "on" else "off"}: $it") }
        } catch (e: RuntimeException) {
            AdbLog.e("Wireless debugging: cannot be switched: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun setting(name: String): Boolean? = try {
        Settings.Global.getInt(context.contentResolver, name, 0) != 0
    } catch (_: RuntimeException) {
        null
    }

    fun start() {
        if (started) return
        started = true
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(WIRELESS), false, settingObserver)
        context.registerReceiver(shutdown, IntentFilter(Intent.ACTION_SHUTDOWN))
        networks.clear()
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        context.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(wifi, network, main)
    }

    fun stop() {
        if (!started) return
        started = false
        context.contentResolver.unregisterContentObserver(settingObserver)
        context.unregisterReceiver(shutdown)
        context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        networks.clear()
    }

    private val settingObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = onSetting()
    }

    /** Only listened to; protected, so only Android can send it. */
    private val shutdown = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onShutdown()
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed { networks[network] = "" }
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = changed { networks[network] = print(link) }
        override fun onLost(network: Network) = changed { networks.remove(network) }

        private fun changed(change: () -> Unit) {
            if (!started) return
            change()
            onWifi(networks.entries.lastOrNull()?.let { WirelessDoor.Wifi(it.key.networkHandle, it.value) })
        }
    }

    internal companion object {
        /** `Settings.Global.ADB_WIFI_ENABLED`, hidden but readable for apps. */
        const val WIRELESS = "adb_wifi_enabled"
        private const val CONSENT = "consent"

        /** 0 if unknown. */
        fun bootCount(context: Context): Int = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: RuntimeException) {
            0
        }

        /**
         * The same at the next visit to a network, and needs no location permission, unlike its name: a hash of what its router
         * says. Not proof: Android keeps its own list of networks where Wireless debugging is allowed.
         */
        fun print(link: LinkProperties): String {
            val gateways = link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway }
            val parts = (gateways.filterIsInstance<Inet4Address>().ifEmpty { gateways }.mapNotNull { it.hostAddress } + listOfNotNull(if (Build.VERSION.SDK_INT >= 30) link.dhcpServerAddress?.hostAddress else null)).distinct().sorted()
            if (parts.isEmpty()) return ""
            val hash = MessageDigest.getInstance("SHA-256").digest((parts + link.domains.orEmpty()).joinToString("|").toByteArray())
            return hash.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}

/** [DoorMemory] in preferences, written at once: the process may end in the next moment. */
internal object DoorPrefs {
    fun read(prefs: SharedPreferences) = DoorMemory(
        seenBoot = prefs.getInt("seen_boot", 0),
        seenOn = if (prefs.contains("seen_on")) prefs.getBoolean("seen_on", false) else null,
        userOff = prefs.getBoolean("user_off", false),
        recovering = prefs.getBoolean("recovering", false),
        temporary = prefs.getBoolean("temporary", false),
        tries = prefs.getInt("tries", 0),
        did = Did.entries.firstOrNull { it.name == prefs.getString("did", null) } ?: Did.NOTHING,
        networks = prefs.getString("networks", "").orEmpty().split(',').filter { it.isNotEmpty() },
    )

    @SuppressLint("ApplySharedPref")
    fun write(prefs: SharedPreferences, m: DoorMemory) {
        prefs.edit()
            .putInt("seen_boot", m.seenBoot)
            .apply { m.seenOn.let { if (it == null) remove("seen_on") else putBoolean("seen_on", it) } }
            .putBoolean("user_off", m.userOff)
            .putBoolean("recovering", m.recovering)
            .putBoolean("temporary", m.temporary)
            .putInt("tries", m.tries)
            .putString("did", m.did.name)
            .putString("networks", m.networks.joinToString(","))
            .commit()
    }
}
