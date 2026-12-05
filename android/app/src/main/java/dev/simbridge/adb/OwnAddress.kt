package dev.simbridge.adb

import java.net.InetAddress
import java.net.NetworkInterface

/**
 * mDNS shows every phone on the Wi-Fi. Only our own adbd may ever get our pairing code or our
 * connection, so services on addresses that are not ours are dropped.
 */
internal object OwnAddress {
    fun all(): List<InetAddress> = NetworkInterface.getNetworkInterfaces().orEmptyList()
        .flatMap { it.inetAddresses.toList() }

    /** Compares raw addresses, so that an IPv6 scope ("fe80::1%wlan0") does not matter. */
    fun firstOwn(candidates: List<InetAddress>, own: List<InetAddress>): InetAddress? =
        candidates.firstOrNull { c ->
            !c.isAnyLocalAddress && !c.isMulticastAddress && own.any { it.address.contentEquals(c.address) }
        }

    private fun <T> java.util.Enumeration<T>?.orEmptyList(): List<T> = this?.toList() ?: emptyList()
}
