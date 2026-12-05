package dev.simbridge.link

import dev.simbridge.link.wifi.InterfaceAddress
import dev.simbridge.link.wifi.LocalPeerPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

class LocalPeerPolicyTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    private fun policy(vararg own: InterfaceAddress) = LocalPeerPolicy { own.toList() }

    private fun wifi(a: String, bits: Int) = InterfaceAddress(ip(a), bits, loopback = false, pointToPoint = false)

    @Test
    fun `peers of the same subnet only`() {
        val p = policy(wifi("192.168.1.10", 24), wifi("10.0.5.1", 23), wifi("fe80::1", 64), wifi("2001:db8:1:2::9", 64))
        assertTrue(p.allows(ip("192.168.1.10"), ip("192.168.1.77")))
        assertFalse(p.allows(ip("192.168.1.10"), ip("192.168.2.77")))
        assertFalse(p.allows(ip("192.168.1.10"), ip("8.8.8.8")))
        assertTrue(p.allows(ip("10.0.5.1"), ip("10.0.4.200")))
        assertFalse(p.allows(ip("10.0.5.1"), ip("10.0.6.1")))
        assertTrue(p.allows(ip("fe80::1"), ip("fe80::abcd")))
        assertTrue(p.allows(ip("2001:db8:1:2::9"), ip("2001:db8:1:2:aaaa::1")))
        assertFalse(p.allows(ip("2001:db8:1:2::9"), ip("2001:db8:1:3::1")))
        assertFalse("families never mix", p.allows(ip("192.168.1.10"), ip("fe80::1")))
        assertFalse("not one of our addresses", p.allows(ip("192.168.9.9"), ip("192.168.9.1")))
    }

    @Test
    fun `VPN, mobile data and absurd prefixes are refused`() {
        val tunnel = InterfaceAddress(ip("10.8.0.2"), 24, loopback = false, pointToPoint = true)
        assertFalse(policy(tunnel).allows(ip("10.8.0.2"), ip("10.8.0.5")))
        assertFalse(policy(wifi("100.70.1.2", 32)).allows(ip("100.70.1.2"), ip("100.70.1.3")))
        assertFalse(policy(wifi("10.1.1.1", 0)).allows(ip("10.1.1.1"), ip("8.8.8.8")))
        assertFalse(policy(wifi("10.1.1.1", -1)).allows(ip("10.1.1.1"), ip("10.1.1.2")))
        assertFalse(policy(wifi("10.1.1.1", 33)).allows(ip("10.1.1.1"), ip("10.1.1.1")))
        assertFalse(policy().allows(ip("10.1.1.1"), ip("10.1.1.2")))
    }

    @Test
    fun `loopback, unspecified and multicast`() {
        assertFalse(LocalPeerPolicy().allows(ip("127.0.0.1"), ip("127.0.0.1")))
        assertTrue(LocalPeerPolicy(allowLoopback = true).allows(ip("127.0.0.1"), ip("127.0.0.1")))
        assertFalse(LocalPeerPolicy(allowLoopback = true).allows(ip("127.0.0.1"), ip("10.0.0.1")))
        val p = policy(wifi("0.0.0.5", 8), wifi("224.0.0.9", 24))
        assertFalse(p.allows(ip("0.0.0.5"), ip("0.0.0.0")))
        assertFalse(p.allows(ip("224.0.0.9"), ip("224.0.0.1")))
    }

    @Test
    fun `link-local scopes are compared`() {
        val bytes = ip("fe80::1").address
        val wlan = Inet6Address.getByAddress(null, bytes, 3)
        val other = Inet6Address.getByAddress(null, bytes, 4)
        val p = policy(InterfaceAddress(wlan, 64, loopback = false, pointToPoint = false))
        assertTrue(p.allows(wlan, ip("fe80::2")))
        assertFalse(p.allows(other, ip("fe80::2")))
    }
}
