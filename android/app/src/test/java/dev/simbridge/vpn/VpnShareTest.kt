package dev.simbridge.vpn

import dev.simbridge.protocol.v1.VpnSharing.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket

class VpnShareTest {
    private val hotspot = Lan(InetAddress.getByName("192.168.43.1") as Inet4Address, 24)
    private val pan = Lan(InetAddress.getByName("192.168.44.1") as Inet4Address, 24)
    private val vpn = object : Exit {
        override fun resolve(host: String) = emptyList<InetAddress>()
        override fun connect(address: InetAddress, port: Int, timeoutMs: Int): Socket = throw java.io.IOException()
    }

    private inner class Phone : VpnShare.World, VpnShare.Proxy {
        override var allowed = false
        override var kept = true
        var shares = emptyList<VpnShare.Shared>()
        var something = false
        var out: Exit? = null
        val due = ArrayList<() -> Unit>()
        var watched = false
        var changes = 0
        val log = ArrayList<String>()

        override fun shared() = shares
        override fun sharing() = something || shares.isNotEmpty()
        override fun vpn() = out
        override fun watch(on: Boolean) {
            watched = on
        }

        override fun later(delayMs: Long, action: () -> Unit) {
            due += action
        }

        override fun changed() {
            changes++
        }

        // the proxy
        var lans = emptySet<Lan>()
        var blocked = false
        override var exit: Exit? = null
            set(value) {
                if (value != field) log += if (value == null) "closed" else "open"
                field = value
            }

        override fun listen(lans: Set<Lan>): Boolean {
            if (lans != this.lans) log += "listen ${lans.size}"
            this.lans = if (blocked) emptySet() else lans
            return !blocked || lans.isEmpty()
        }

        override fun pacUrl(lan: Lan) = if (lan in lans) "http://${lan.address.hostAddress}:8787/proxy.pac" else null
        fun run() = due.toList().also { due.clear() }.forEach { it() }
    }

    private val phone = Phone()
    private val share = VpnShare(phone, phone).also { it.begin() }
    private val state get() = share.state().state
    private fun wifi() = listOf(VpnShare.Shared(VpnShare.Kind.WIFI, hotspot))

    @Test fun offUntilTheUserWantsIt() {
        phone.shares = wifi()
        phone.out = vpn
        share.onHint()
        assertEquals(State.NOT_ALLOWED, state)
        assertEquals(emptyList<String>(), phone.log)
        assertFalse(phone.watched)
        share.allow(true)
        assertTrue(phone.watched)
        assertEquals(State.ON, state)
        assertEquals("http://192.168.43.1:8787/proxy.pac", share.state().pacUrl)
        share.allow(false)
        assertEquals(State.NOT_ALLOWED to "", state to share.state().pacUrl)
        assertFalse(phone.watched)
        assertNull(phone.exit)
        assertEquals(emptySet<Lan>(), phone.lans)
    }

    @Test fun withoutAVpnItRefusesAndWithoutAWordToAnybody() {
        share.allow(true)
        assertEquals(State.NOT_SHARED, state)
        phone.shares = wifi()
        share.onHint()
        // The file for the configuration is there, so that no device goes out directly because it is missing; nothing goes through.
        assertEquals(State.NO_VPN, state)
        assertTrue(share.state().pacUrl.isNotEmpty())
        assertNull(phone.exit)
        phone.out = vpn
        share.onHint()
        assertEquals(State.ON, state)
        phone.out = null
        share.onHint()
        assertEquals(State.NO_VPN, state)
        assertNull("closed at once", phone.exit)
    }

    @Test fun theWayOutEndsBeforeThePlaceWhereItIsOffered() {
        share.allow(true)
        phone.shares = wifi()
        phone.out = vpn
        share.onHint()
        phone.log.clear()
        phone.shares = emptyList()
        share.onHint()
        assertEquals(listOf("closed", "listen 0"), phone.log)
        assertEquals(State.NOT_SHARED, state)
    }

    @Test fun notWhileAndroidMayEndSimBridge() {
        phone.kept = false
        phone.shares = wifi()
        phone.out = vpn
        share.allow(true)
        assertEquals(State.NOT_SHARED, state)
        phone.kept = true
        share.onHint()
        assertEquals(State.ON, state)
    }

    @Test fun bothNetworks() {
        share.allow(true)
        phone.out = vpn
        phone.shares = wifi() + VpnShare.Shared(VpnShare.Kind.BLUETOOTH, pan)
        share.onHint()
        assertEquals("http://192.168.43.1:8787/proxy.pac" to "http://192.168.44.1:8787/proxy.pac", share.state().pacUrl to share.state().bluetoothPacUrl)
        phone.shares = phone.shares.drop(1)
        share.onHint()
        assertEquals("" to "http://192.168.44.1:8787/proxy.pac", share.state().pacUrl to share.state().bluetoothPacUrl)
    }

    @Test fun theAddressComesAMomentLater() {
        share.allow(true)
        phone.out = vpn
        phone.something = true
        share.onHint()
        assertEquals(State.NOT_SHARED, state)
        phone.shares = wifi()
        phone.run()
        assertEquals(State.ON, state)
        phone.run()
        assertTrue(phone.due.isEmpty())
    }

    @Test fun aPlaceThatIsTakenIsTriedAgainForAWhile() {
        share.allow(true)
        phone.shares = wifi()
        phone.blocked = true
        share.onHint()
        assertEquals(State.FAILED, state)
        repeat(50) { phone.run() }
        assertTrue("not for ever", phone.due.isEmpty())
        phone.blocked = false
        share.onHint()
        assertEquals(State.NO_VPN, state)
    }

    @Test fun onlyWhatIsNewIsSaid() {
        share.allow(true)
        phone.shares = wifi()
        share.onHint()
        val before = phone.changes
        repeat(5) { share.onHint() }
        assertEquals(before, phone.changes)
    }
}
