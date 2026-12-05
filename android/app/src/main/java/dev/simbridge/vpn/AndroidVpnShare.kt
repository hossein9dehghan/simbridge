package dev.simbridge.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import dev.simbridge.link.LinkState
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.server.AndroidSharing
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** [VpnShare] on the real phone. Logs nothing. */
internal class AndroidVpnShare private constructor(private val context: Context) : VpnShare.World {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "vpn-share").apply { isDaemon = true } }
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val prefs = context.getSharedPreferences("vpn_share", Context.MODE_PRIVATE)
    private val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simbridge:vpn")
        .apply { setReferenceCounted(false) }
    private val listeners = LinkedHashSet<() -> Unit>()

    /** For the iPhones, set once by the app. Any thread. */
    @Volatile var onChanged: () -> Unit = {}

    private val proxy = VpnProxy(isOwn = { runCatching { NetworkInterface.getByInetAddress(it) }.getOrNull() != null }, moving = ::moving)
    val share = VpnShare(this, proxy)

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

    override val kept: Boolean get() = SimBridgeLink.isEnabled(context) && SimBridgeLink.state.phase == LinkState.Phase.ON

    // ------------------------------------------------------------ what is shared

    private fun tethered(): List<Pair<VpnShare.Kind, String>> = runCatching {
        val sticky = context.registerReceiver(null, IntentFilter(AndroidSharing.TETHER_STATE))
        val others = upstream()
        sticky?.getStringArrayListExtra("tetherArray").orEmpty().filter { it !in others }.mapNotNull { name ->
            when {
                AndroidSharing.wifiInterface(name) -> VpnShare.Kind.WIFI to name
                AndroidSharing.bluetoothInterface(name) -> VpnShare.Kind.BLUETOOTH to name
                else -> null // a cable
            }
        }
    }.getOrDefault(emptyList())

    /** The interfaces that this phone is itself online through: never one of these. */
    @Suppress("DEPRECATION")
    private fun upstream(): Set<String> = connectivity.allNetworks.filter {
        connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.mapNotNull { connectivity.getLinkProperties(it)?.interfaceName }.toSet()

    override fun sharing() = tethered().isNotEmpty()

    override fun shared(): List<VpnShare.Shared> = tethered().flatMap { (kind, name) ->
        runCatching { NetworkInterface.getByName(name)?.interfaceAddresses.orEmpty() }.getOrDefault(emptyList()).mapNotNull { a ->
            val address = a.address as? Inet4Address ?: return@mapNotNull null
            if (address.isSiteLocalAddress) VpnShare.Shared(kind, Lan(address, a.networkPrefixLength.toInt())) else null
        }
    }

    // ------------------------------------------------------------ the way out

    /** SimBridge's default network, if it is a VPN. */
    @Volatile private var vpn: Network? = null

    override fun vpn(): Exit? = vpn?.let(::VpnExit)

    /** Sockets and names are bound to this one network: when it ends they fail, and go nowhere else. */
    private data class VpnExit(private val network: Network) : Exit {
        override fun resolve(host: String): List<InetAddress> = network.getAllByName(host).toList()

        override fun connect(address: InetAddress, port: Int, timeoutMs: Int): Socket {
            val socket = network.socketFactory.createSocket()
            try {
                socket.connect(InetSocketAddress(address, port), timeoutMs)
            } catch (e: Exception) {
                socket.close()
                throw e as? IOException ?: IOException(e)
            }
            return socket
        }
    }

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            now(network.takeIf { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) })

        override fun onLost(network: Network) = now(null)

        private fun now(next: Network?) {
            if (next == vpn) return
            vpn = next
            hint()
        }
    }

    private val hints = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = hint()
    }

    private fun hint() = worker.execute(share::onHint)

    /** The user of this phone. */
    fun allow(on: Boolean) = worker.execute { share.allow(on) }

    private var watching = false

    override fun watch(on: Boolean) {
        main.post {
            if (on == watching) return@post
            watching = on
            if (on) {
                val filter = IntentFilter(AndroidSharing.TETHER_STATE)
                if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(hints, filter, Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(hints, filter)
                connectivity.registerDefaultNetworkCallback(networks, main)
                SimBridgeLink.listen(onLink)
            } else {
                context.unregisterReceiver(hints)
                connectivity.unregisterNetworkCallback(networks)
                SimBridgeLink.unlisten(onLink)
                vpn = null
            }
        }
    }

    private val onLink: (LinkState) -> Unit = { hint() }

    override fun later(delayMs: Long, action: () -> Unit) {
        worker.schedule(action, delayMs, TimeUnit.MILLISECONDS)
    }

    override fun changed() {
        onChanged()
        main.post { listeners.toList().forEach { it() } }
    }

    // ------------------------------------------------------------ awake

    @Volatile private var heldMs = 0L

    /** While bytes move the phone stays awake, and a little longer; the link's foreground service keeps the network open in deep sleep. */
    private fun moving() {
        val now = SystemClock.elapsedRealtime()
        if (now - heldMs < HOLD_MS / 2) return
        heldMs = now
        awake.acquire(HOLD_MS)
    }

    companion object {
        private const val HOLD_MS = 20_000L

        @Volatile private var instance: AndroidVpnShare? = null

        /** Main thread for the first time. */
        fun get(context: Context): AndroidVpnShare = instance ?: synchronized(this) {
            instance ?: AndroidVpnShare(context.applicationContext).also {
                instance = it
                it.worker.execute(it.share::begin)
            }
        }
    }
}
