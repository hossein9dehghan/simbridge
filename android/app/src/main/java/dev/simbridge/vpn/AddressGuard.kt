package dev.simbridge.vpn

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Where the proxy may connect to: addresses of the public internet only. Not this phone, not the networks that it is in, and nothing that
 * stands for one of those in another notation. No Android classes.
 */
internal object AddressGuard {
    fun isPublic(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> isPublic4(address.address)
        is Inet6Address -> isPublic6(address.address)
        else -> false
    }

    private fun isPublic4(b: ByteArray) = BLOCKED4.none { it.contains(b) }

    private fun isPublic6(b: ByteArray): Boolean {
        for ((net, at) in EMBEDDING) if (net.contains(b)) return isPublic4(b.copyOfRange(at, at + 4))
        // Global unicast is 2000::/3; everything else is local, multicast or not given to anybody.
        return GLOBAL.contains(b) && BLOCKED6.none { it.contains(b) }
    }

    private class Net(text: String) {
        private val bytes = InetAddress.getByName(text.substringBefore('/')).address
        private val bits = text.substringAfter('/').toInt()
        fun contains(b: ByteArray) = sameStart(bytes, b, bits)
    }

    /** The first [bits] are the same. */
    fun sameStart(a: ByteArray, b: ByteArray, bits: Int): Boolean {
        if (a.size != b.size) return false
        for (i in 0 until bits) {
            val mask = 0x80 shr (i % 8)
            if ((a[i / 8].toInt() xor b[i / 8].toInt()) and mask != 0) return false
        }
        return true
    }

    private val BLOCKED4 = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
        "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
    ).map(::Net)

    private val GLOBAL = Net("2000::/3")

    /** Teredo, documentation, ORCHID and other assignments that are no hosts of the internet. */
    private val BLOCKED6 = listOf("2001::/23", "2001:db8::/32", "3fff::/20").map(::Net)

    /** IPv6 that is an IPv4 address inside, and where: NAT64 and 6to4. Java itself turns ::ffff:a.b.c.d into an IPv4 address. */
    private val EMBEDDING = listOf(Net("64:ff9b::/96") to 12, Net("2002::/16") to 2)
}
