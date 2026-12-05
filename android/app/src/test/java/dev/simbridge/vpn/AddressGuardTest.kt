package dev.simbridge.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class AddressGuardTest {
    private fun isPublic(address: String) = AddressGuard.isPublic(InetAddress.getByName(address))

    @Test fun theInternet() {
        for (a in listOf("1.1.1.1", "8.8.8.8", "100.63.255.255", "100.128.0.0", "172.15.0.1", "172.32.0.1", "192.167.0.1", "198.17.0.1", "223.255.255.255", "2606:4700::1111", "2a00:1450::1")) assertTrue(a, isPublic(a))
    }

    @Test fun thisPhoneAndEveryNetworkOfItsOwn() {
        val no = listOf(
            "0.0.0.0", "0.1.2.3", "10.0.0.1", "100.64.0.1", "127.0.0.1", "127.255.0.1", "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.168.43.1", "192.0.0.1", "198.18.0.1",
            "224.0.0.251", "239.255.255.250", "240.0.0.1", "255.255.255.255", "::", "::1", "fe80::1", "fec0::1", "fc00::1", "fd12::1", "ff02::fb", "2001:db8::1",
        )
        for (a in no) assertFalse(a, isPublic(a))
    }

    @Test fun theSameInAnotherNotation() {
        val no = listOf(
            "::ffff:127.0.0.1", "::ffff:192.168.0.1", "::127.0.0.1", "::10.0.0.1", "64:ff9b::7f00:1", "64:ff9b::a00:1", "64:ff9b:1::a00:1", "2002:7f00:1::", "2002:c0a8:101::1", "2001::1",
        )
        for (a in no) assertFalse(a, isPublic(a))
        assertTrue("a public address behind NAT64", isPublic("64:ff9b::808:808"))
        assertTrue(isPublic("2002:808:808::1"))
        for (a in listOf("2130706433", "127.1")) { // as some systems understand it
            val address = runCatching { InetAddress.getByName(a) }.getOrNull() ?: continue
            assertFalse(a, AddressGuard.isPublic(address))
        }
    }

    @Test fun onlyDevicesOfTheSharedNetwork() {
        fun v4(a: String) = InetAddress.getByName(a) as Inet4Address
        val lan = Lan(v4("192.168.43.1"), 24)
        for (a in listOf("192.168.43.2", "192.168.43.254")) assertTrue(a, lan.admits(v4(a)))
        // This phone itself, the network it is a guest in, the internet, and what is no address of a device.
        for (a in listOf("192.168.43.1", "192.168.44.2", "192.168.1.7", "10.0.0.2", "127.0.0.1", "8.8.8.8", "::1", "fe80::1", "2a00::1")) assertFalse(a, lan.admits(InetAddress.getByName(a)))
        assertTrue(Lan(v4("172.20.10.1"), 28).admits(v4("172.20.10.14")))
        assertFalse(Lan(v4("172.20.10.1"), 28).admits(v4("172.20.10.17")))
        assertFalse("not a network that everybody is in", Lan(v4("192.168.43.1"), 0).admits(v4("8.8.8.8")))
    }
}
