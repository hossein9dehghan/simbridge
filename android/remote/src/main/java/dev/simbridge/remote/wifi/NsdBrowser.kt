package dev.simbridge.remote.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import dev.simbridge.link.wifi.UserTimeout
import dev.simbridge.protocol.link.MdnsTag
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.NetworkPath
import java.net.Socket

/** Android's NsdManager and networks. */
class NsdBrowser(context: Context, private val loop: Loop) : WifiBrowser {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val multicast = context.getSystemService(WifiManager::class.java)?.createMulticastLock("SimBridge:remote")?.apply { setReferenceCounted(false) }
    private lateinit var events: WifiBrowser.Events
    private var discovery: Discovery? = null
    private val wifis = LinkedHashSet<Network>()
    private var tunnel = false

    @Volatile
    private var wifi: Network? = null

    /** Bound to the Wi-Fi first: a VPN or mobile data may have taken the usual way. Where Android does not allow that (a VPN without exceptions), the usual one is next. */
    val sockets = SocketMaker { other -> if (other) Socket() else wifi?.socketFactory?.createSocket() ?: Socket() }

    override fun begin(events: WifiBrowser.Events) {
        this.events = events
        connectivity.registerNetworkCallback(
            // A router without internet is enough.
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = changed { wifis += network }
                override fun onLost(network: Network) = changed { wifis -= network }
            },
        )
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val now = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                if (now != tunnel) changed { tunnel = now }
            }
        })
    }

    private fun changed(change: () -> Unit) {
        loop.post {
            val before = wifi
            change()
            wifi = wifis.lastOrNull()
            // Another network: what was found there says nothing.
            if (wifi != before && discovery != null) {
                stop()
                start()
            }
            events.onPath(NetworkPath(wifis.isNotEmpty(), tunnel, wifis.map { it.toString() }))
        }
    }

    override fun start() {
        if (discovery != null) return
        try {
            multicast?.acquire()
        } catch (_: RuntimeException) {
            // Some phones need it, and some do not give it.
        }
        discovery = Discovery().also { it.begin() }
    }

    override fun stop() {
        discovery?.end()
        discovery = null
        try {
            multicast?.release()
        } catch (_: RuntimeException) {
        }
    }

    /** One search: NsdManager wants a separate listener object for each. On the loop. */
    private inner class Discovery : NsdManager.DiscoveryListener {
        private var over = false
        private val queue = ResolveQueue<NsdServiceInfo>(::resolve) { if (!over) events.onServices(it) }

        fun begin() = try {
            nsd.discoverServices(MdnsTag.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, this)
        } catch (_: RuntimeException) {
            again()
        }

        fun end() {
            over = true
            try {
                nsd.stopServiceDiscovery(this)
            } catch (_: RuntimeException) {
                // It never began.
            }
        }

        private fun again() {
            loop.later(RETRY_MS) {
                if (over || discovery !== this) return@later
                discovery = Discovery().also { it.begin() }
            }
        }

        private fun resolve(name: String, info: NsdServiceInfo) {
            val listener = object : NsdManager.ResolveListener {
                override fun onServiceResolved(found: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = found.host
                    val txt = found.attributes.mapValues { (_, v) -> v?.toString(Charsets.US_ASCII).orEmpty() }
                    loop.post { if (host == null) queue.failed(name) else queue.resolved(name, WifiService(name, host, found.port, txt)) }
                }

                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = loop.post { queue.failed(name) }
            }
            try {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, listener)
            } catch (_: RuntimeException) {
                loop.post { queue.failed(name) }
            }
        }

        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = again()
        override fun onServiceFound(info: NsdServiceInfo) = loop.post { if (!over) queue.found(info.serviceName, info) }
        override fun onServiceLost(info: NsdServiceInfo) = loop.post { if (!over) queue.lost(info.serviceName) }
    }

    companion object {
        private const val RETRY_MS = 2_000L

        /** The phone left the Wi-Fi: noticed soon after something was sent. */
        fun tune(socket: Socket) = UserTimeout.set(socket)
    }
}
