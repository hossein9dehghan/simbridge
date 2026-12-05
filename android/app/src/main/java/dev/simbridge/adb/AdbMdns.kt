package dev.simbridge.adb

import android.annotation.TargetApi
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.InetAddress
import java.util.concurrent.Executor

/** Where our own adbd listens. [host] is one of this phone's addresses. */
internal data class AdbEndpoint(val host: InetAddress, val port: Int)

/**
 * Finds one Wireless debugging port of this phone (see [PAIRING] and [CONNECT]) with mDNS.
 * Services of other phones are ignored. Instance names contain the serial number, so they are
 * never logged.
 *
 * Use from the main thread; [onEndpoint] (every new port) and [onError] are called on it.
 */
internal class AdbMdns(
    context: Context,
    private val serviceType: String,
    private val onEndpoint: (AdbEndpoint) -> Unit,
    /** Only the instance of this name. */
    private val only: String? = null,
    private val onError: (String) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    private var discovery: NsdManager.DiscoveryListener? = null
    private var lastEndpoint: AdbEndpoint? = null

    // API 34+: one live callback per service. Before: resolveService, one at a time.
    private val callbacks = HashMap<String, Any>()
    private val resolveQueue = ArrayDeque<Pending>()
    private var resolving = false

    private class Pending(val info: NsdServiceInfo, val attempt: Int)

    fun start() {
        if (discovery != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = AdbLog.i("mdns: looking for $serviceType")
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = AdbLog.e("mdns: stop failed ($errorCode)")
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) = ifCurrent(this) {
                discovery = null
                onError("mDNS discovery failed to start (error $errorCode)")
            }
            override fun onServiceFound(info: NsdServiceInfo) = ifCurrent(this) { found(info) }
            override fun onServiceLost(info: NsdServiceInfo) = ifCurrent(this) { lost(info) }
        }
        discovery = listener
        nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        val listener = discovery ?: return
        discovery = null
        runCatching { nsd.stopServiceDiscovery(listener) }
        resolveQueue.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            callbacks.values.forEach { unregister(it) }
        }
        callbacks.clear()
        lastEndpoint = null
    }

    private fun ifCurrent(listener: NsdManager.DiscoveryListener, action: () -> Unit) {
        main.post { if (discovery === listener) action() }
    }

    private fun found(info: NsdServiceInfo) {
        if (only != null && info.serviceName != only) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            follow(info)
        } else {
            resolveQueue.addLast(Pending(info, attempt = 1))
            resolveNext()
        }
    }

    private fun lost(info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            callbacks.remove(info.serviceName)?.let { unregister(it) }
        }
        resolveQueue.removeAll { it.info.serviceName == info.serviceName }
        // The same port coming back must be reported again.
        lastEndpoint = null
    }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun follow(info: NsdServiceInfo) {
        val name = info.serviceName
        if (name in callbacks) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                AdbLog.e("mdns: resolve failed ($errorCode)")
                if (callbacks[name] === this) callbacks.remove(name)
            }
            override fun onServiceUpdated(updated: NsdServiceInfo) {
                if (callbacks[name] === this) report(updated.hostAddresses, updated.port)
            }
            override fun onServiceLost() = Unit
            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        callbacks[name] = callback
        runCatching { nsd.registerServiceInfoCallback(info, mainExecutor, callback) }.onFailure {
            callbacks.remove(name)
            AdbLog.e("mdns: cannot resolve", it)
        }
    }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregister(callback: Any) {
        // Throws when its registration has failed meanwhile.
        runCatching { nsd.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback) }
    }

    @Suppress("DEPRECATION") // the replacement is API 34+, handled in follow()
    private fun resolveNext() {
        if (resolving || discovery == null) return
        val pending = resolveQueue.removeFirstOrNull() ?: return
        val owner = discovery
        resolving = true
        nsd.resolveService(pending.info, object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    resolving = false
                    if (discovery === owner) report(listOfNotNull(info.host), info.port)
                    resolveNext()
                }
            }

            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post {
                    resolving = false
                    if (discovery === owner && pending.attempt < RESOLVE_ATTEMPTS) {
                        main.postDelayed({
                            if (discovery === owner) {
                                resolveQueue.addLast(Pending(pending.info, pending.attempt + 1))
                                resolveNext()
                            }
                        }, RESOLVE_RETRY_MS)
                    } else {
                        AdbLog.e("mdns: resolve failed ($errorCode)")
                    }
                    resolveNext()
                }
            }
        })
    }

    private fun report(addresses: List<InetAddress>, port: Int) {
        if (port !in 1..65535) return
        val own = OwnAddress.firstOwn(addresses, OwnAddress.all()) ?: return
        val endpoint = AdbEndpoint(own, port)
        if (endpoint == lastEndpoint) return
        lastEndpoint = endpoint
        AdbLog.i("mdns: $serviceType on this phone, port $port")
        onEndpoint(endpoint)
    }

    companion object {
        /** Advertised only while the "Pair device with pairing code" dialog is open. */
        const val PAIRING = "_adb-tls-pairing._tcp"
        /** Advertised while Wireless debugging is on. */
        const val CONNECT = "_adb-tls-connect._tcp"

        private const val RESOLVE_ATTEMPTS = 5
        private const val RESOLVE_RETRY_MS = 500L
    }
}
