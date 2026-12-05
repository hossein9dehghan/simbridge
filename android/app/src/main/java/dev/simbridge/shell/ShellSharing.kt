package dev.simbridge.shell

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import dev.simbridge.server.ShareDevice
import dev.simbridge.server.ShareEngine
import dev.simbridge.server.ShareNetwork
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [ShareDevice] with what com.android.shell may use: TETHER_PRIVILEGED to switch, NETWORK_SETTINGS to read.
 * Asks for no exemption from the carrier's check, and writes no configuration.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal class ShellSharing(private val executor: Executor) : ShareDevice {
    private val context: Context get() = FakeContext.instance
    private val tethering = ShellTethering(WIFI, executor)
    private val wifi: WifiManager by lazy { context.getSystemService(WifiManager::class.java) }

    @Volatile private var supported: Boolean? = null
    @Volatile private var clients: Int? = null
    @Volatile private var frequency = 0

    override val ways = tethering.ways
    override fun start(way: Int, ui: Boolean, result: (Int) -> Unit) = tethering.start(way, ui, result)
    override fun stop(way: Int) = tethering.stop(way)

    override fun ap(): ShareDevice.Ap = runCatching {
        when (WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as Int) {
            10 -> ShareDevice.Ap.STOPPING
            12 -> ShareDevice.Ap.STARTING
            13 -> ShareDevice.Ap.ON
            11, 14 -> ShareDevice.Ap.OFF // 14: the last start failed
            else -> ShareDevice.Ap.UNKNOWN
        }
    }.getOrDefault(ShareDevice.Ap.UNKNOWN)

    @Suppress("DEPRECATION")
    override fun network(): ShareNetwork? = runCatching {
        if (Build.VERSION.SDK_INT < 30) return null // told in another way, and there is no way to switch it either
        val config = WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wifi) as SoftApConfiguration
        ShareNetwork(config.ssid.orEmpty(), config.passphrase.orEmpty(), config.securityType)
    }.getOrNull()

    override fun supported() = supported
    override fun clients() = clients
    override fun frequencyMhz() = frequency

    /** What Android tells by itself. Each of them may be missing. Returns why, for the probe. */
    fun listen(): List<String> = listOf(
        "tethering events" to {
            tethering.listen { method, args -> if (method.name == "onTetheringSupported") supported = args.firstOrNull() as? Boolean }
        },
        "hotspot events" to {
            val type = Class.forName("android.net.wifi.WifiManager\$SoftApCallback")
            val callback = Proxy.newProxyInstance(type.classLoader, arrayOf(type), ShellTethering.Handler { method, args -> onSoftAp(method.name, args) })
            WifiManager::class.java.getMethod("registerSoftApCallback", Executor::class.java, type).invoke(wifi, executor, callback)
        },
    ).map { (name, register) -> "$name: " + runCatching(register).fold({ "yes" }, { (it.cause ?: it).javaClass.simpleName }) }

    private fun onSoftAp(name: String, args: Array<Any?>) {
        val list = args.lastOrNull() as? List<*>
        when (name) {
            // Android 12 and later also tell it for each access point; this one is for all of them.
            "onConnectedClientsChanged" -> if (args.size == 1 && list != null) clients = list.size
            "onInfoChanged" -> {
                val info = if (list != null) list.firstOrNull() else args.firstOrNull()
                frequency = if (info == null) 0 else runCatching { info.javaClass.getMethod("getFrequency").invoke(info) as Int }.getOrDefault(0)
            }
        }
    }

    companion object {
        private const val WIFI = 0

        /** With its own thread. Nothing of Android is touched before the first question. */
        fun engine(tell: (List<String>) -> Unit = {}): ShareEngine {
            val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, "sharing").apply { isDaemon = true } }
            val device = ShellSharing(thread)
            thread.execute { tell(device.listen()) }
            return ShareEngine(
                device, later = { ms, action -> thread.schedule({ runCatching(action) }, ms, TimeUnit.MILLISECONDS) }, nowMs = { System.nanoTime() / 1_000_000 },
            )
        }
    }
}
