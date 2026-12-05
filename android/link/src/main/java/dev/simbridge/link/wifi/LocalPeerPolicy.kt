package dev.simbridge.link.wifi

import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/** One address of a network interface. */
internal class InterfaceAddress(val address: InetAddress, val prefixLength: Int, val loopback: Boolean, val pointToPoint: Boolean)

/**
 * Accepts TCP peers on the same local network only, so that the server is not reachable through mobile data or a
 * VPN. Defence in depth: authentication comes from the handshake alone.
 */
internal class LocalPeerPolicy(
    private val allowLoopback: Boolean = false,
    private val interfaces: () -> List<InterfaceAddress> = ::systemInterfaces,
) {
    fun allows(local: InetAddress, peer: InetAddress): Boolean {
        if (local.isLoopbackAddress || peer.isLoopbackAddress) return allowLoopback && local.isLoopbackAddress && peer.isLoopbackAddress
        if (peer.isAnyLocalAddress || peer.isMulticastAddress) return false
        val own = interfaces().firstOrNull { it.address.address.contentEquals(local.address) && sameScope(it.address, local) } ?: return false
        if (own.loopback || own.pointToPoint) return false
        return samePrefix(own.address.address, peer.address, own.prefixLength)
    }

    private fun sameScope(a: InetAddress, b: InetAddress): Boolean =
        a !is Inet6Address || b !is Inet6Address || !a.isLinkLocalAddress || a.scopeId == 0 || b.scopeId == 0 || a.scopeId == b.scopeId

    private fun samePrefix(a: ByteArray, b: ByteArray, bits: Int): Boolean {
        // A /0 or a nonsensical prefix must not turn into "everyone".
        if (a.size != b.size || bits !in 8..a.size * 8) return false
        for (i in 0 until bits) {
            val mask = 0x80 ushr (i % 8)
            if ((a[i / 8].toInt() xor b[i / 8].toInt()) and mask != 0) return false
        }
        return true
    }

    private companion object {
        fun systemInterfaces(): List<InterfaceAddress> = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }.flatMap { nif ->
                nif.interfaceAddresses.map { InterfaceAddress(it.address, it.networkPrefixLength.toInt(), nif.isLoopback, nif.isPointToPoint) }
            }
        } catch (_: SocketException) {
            emptyList()
        }
    }
}
