package dev.simbridge.link.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dev.simbridge.protocol.link.MdnsRegistration
import dev.simbridge.protocol.link.MdnsTag

/**
 * Publishes the TCP port as `_simbridge._tcp`. Every registration has a new random name and nonce; it is renewed
 * whenever a Wi-Fi network appears, so that two networks never see the same one.
 */
internal class NsdPublisher(context: Context, private val deviceId: ByteArray, private val port: Int) : AutoCloseable {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var current: Registration? = null
    private var closed = false

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = renew()
    }

    init {
        renew() // also covers our own hotspot, which is not a Network
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // a router without internet is enough
            .build()
        connectivity.registerNetworkCallback(wifi, networks)
    }

    /** One registration: NsdManager wants a separate listener object for each. */
    private inner class Registration : NsdManager.RegistrationListener {
        private var registered = false
        private var dropped = false

        override fun onServiceRegistered(info: NsdServiceInfo) = synchronized(this@NsdPublisher) {
            registered = true
            if (dropped) unregister()
        }

        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = synchronized(this@NsdPublisher) {
            if (current === this) current = null // retried when the network changes
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit

        fun drop() {
            dropped = true
            if (registered) unregister()
        }

        private fun unregister() {
            registered = false
            try {
                nsd.unregisterService(this)
            } catch (_: IllegalArgumentException) {
                // already gone
            }
        }
    }

    private fun renew() = synchronized(this) {
        if (closed) return
        current?.drop()
        val fresh = MdnsRegistration.create(deviceId)
        val info = NsdServiceInfo().apply {
            serviceName = fresh.instanceName
            serviceType = MdnsTag.SERVICE_TYPE
            port = this@NsdPublisher.port
            fresh.txt.forEach { (key, value) -> setAttribute(key, value) }
        }
        current = Registration().also { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, it) }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            current?.drop()
            current = null
        }
        connectivity.unregisterNetworkCallback(networks)
    }
}
