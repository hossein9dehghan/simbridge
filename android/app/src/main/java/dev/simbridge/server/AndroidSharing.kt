package dev.simbridge.server

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import dev.simbridge.checkup.AndroidCheckup
import dev.simbridge.protocol.v1.SharingState.Internet
import dev.simbridge.vpn.AndroidVpnShare

/** [SharingControl]s on the real phone, over Wi-Fi and over Bluetooth. */
internal class AndroidSharing private constructor(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val server = ServerLink.get(context)
    private val prefs = context.getSharedPreferences("sharing", Context.MODE_PRIVATE)
    private val listeners = LinkedHashSet<() -> Unit>()

    /** For the iPhones, set once by the app. Any thread. */
    @Volatile var onChanged: () -> Unit = {}

    val wifi = SharingControl(Wifi())
    val bluetooth = SharingControl(Bluetooth())
    val ways = SharingWays(wifi, bluetooth, ::bluetoothName) { AndroidVpnShare.get(context).share.state() }

    /** Android tells every app when the hotspot changes; nothing in the broadcast is trusted or used. */
    private val hints = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = ways.onHint()
    }

    private fun start() {
        val filter = IntentFilter(TETHER_STATE).apply {
            addAction(AP_STATE)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(hints, filter, Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(hints, filter)
        var was = false to false
        server.listen {
            val now = server.canShare to canShareBluetooth
            if (now != was) {
                was = now
                ways.onHint()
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

    val canShare: Boolean get() = server.canShare
    val canShareBluetooth: Boolean get() = server.canShareBluetooth

    /** The interfaces that are shared now; which of them is which only their names tell. */
    private fun shared(which: (String) -> Boolean): Boolean = runCatching {
        val sticky = context.registerReceiver(null, IntentFilter(TETHER_STATE))
        sticky?.getStringArrayListExtra("tetherArray").orEmpty().any(which)
    }.getOrDefault(false)

    @SuppressLint("MissingPermission") // without it there is no name
    private fun bluetoothName(): String = runCatching { context.getSystemService(BluetoothManager::class.java).adapter.name }.getOrNull().orEmpty()

    private fun internet(): Internet = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val c = manager.getNetworkCapabilities(manager.activeNetwork)
        when {
            c == null || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> Internet.NO_INTERNET
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Internet.MOBILE
            else -> Internet.OTHER_NETWORK
        }
    }.getOrDefault(Internet.INTERNET_UNSPECIFIED)

    /** Null until Android answered; it does not change. */
    private var both: Boolean? = null

    private fun mayDropWifi(): Boolean {
        val together = both ?: runCatching { Build.VERSION.SDK_INT >= 30 && context.getSystemService(WifiManager::class.java).isStaApConcurrencySupported }.getOrNull()?.also { both = it }
        return together != true
    }

    private inner class Wifi : World("", 0) {
        override val connected: Boolean get() = server.canShare
        override fun ask(request: (ShareRequests) -> ShareReport, then: (ShareReport?) -> Unit) = server.share(request, then)
        override fun hotspotOn() = shared(::wifiInterface)
        override fun mayDropWifi() = this@AndroidSharing.mayDropWifi()

        override fun checkServer() {
            main.post(server::checkAfterSharing)
        }
    }

    private inner class Bluetooth : World("bluetooth_", 1) {
        override val connected: Boolean get() = server.canShareBluetooth
        override fun ask(request: (ShareRequests) -> ShareReport, then: (ShareReport?) -> Unit) = server.share({ request(it.bluetoothShare) }, then)
        override fun hotspotOn() = shared(::bluetoothInterface)
        override fun mayDropWifi() = false
    }

    /** [key] and [number]: of its timer. How long it is, is one setting for both. */
    private abstract inner class World(private val key: String, private val number: Int) : SharingControl.World {
        private val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simbridge:sharing")
            .apply { setReferenceCounted(false) }

        override val possible: Boolean get() = AndroidCheckup.versions.helper
        override fun internet() = this@AndroidSharing.internet()

        override fun startServer() {
            main.post(server::startForSharing)
        }

        override fun later(delayMs: Long, action: () -> Unit) {
            main.postDelayed(action, delayMs)
        }

        override fun changed() {
            onChanged()
            main.post { listeners.toList().forEach { it() } }
        }

        override fun hold(on: Boolean) {
            if (on) awake.acquire(HOLD_MS) else if (awake.isHeld) awake.release()
        }

        override fun nowMs() = SystemClock.elapsedRealtime()

        override var minutes: Int
            get() = prefs.getInt("minutes", 0)
            set(value) = prefs.edit().putInt("minutes", value).apply()

        /** Of this start of the phone only. */
        override var deadlineMs: Long?
            get() = prefs.getLong("${key}deadline", 0).takeIf { it > 0 && prefs.getInt("${key}boot", -1) == boot() }
            set(value) {
                prefs.edit().putLong("${key}deadline", value ?: 0).putInt("${key}boot", boot()).commit() // it costs money if it is lost
                val alarms = context.getSystemService(AlarmManager::class.java)
                val intent = PendingIntent.getBroadcast(context, number, Intent(context, SharingTimer::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                if (value == null) alarms.cancel(intent) else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, value, intent)
            }
    }

    private fun boot() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    companion object {
        const val TETHER_STATE = "android.net.conn.TETHER_STATE_CHANGED"
        private const val AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val HOLD_MS = 45_000L

        /** AOSP's and Samsung's names: wlan1, ap0, swlan0, softap0, wifi1; not rndis0, ncm0, usb0, bt-pan, eth0. */
        fun wifiInterface(name: String): Boolean = WIFI_NAMES.matches(name)

        fun bluetoothInterface(name: String): Boolean = BLUETOOTH_NAMES.matches(name)

        private val BLUETOOTH_NAMES = Regex("bt-pan|bnep[0-9]*")
        private val WIFI_NAMES = Regex("(s?wlan|ap|softap|wifi|ap_br_[a-z]+)[0-9_a-z]*")

        @Volatile private var instance: AndroidSharing? = null

        /** Main thread for the first time. */
        fun get(context: Context): AndroidSharing = instance ?: synchronized(this) {
            instance ?: AndroidSharing(context.applicationContext).also {
                instance = it
                it.start()
            }
        }
    }
}

/** The end of one of the user's timers. Reads nothing from the intent. */
class SharingTimer : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AndroidSharing.get(context).ways.onTimer()
}
