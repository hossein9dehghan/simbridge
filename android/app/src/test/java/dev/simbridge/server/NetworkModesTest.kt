package dev.simbridge.server

import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import dev.simbridge.server.FakeControlPhone.Companion.ALL_NETWORKS
import dev.simbridge.server.FakeControlPhone.Companion.GSM
import dev.simbridge.server.FakeControlPhone.Companion.IWLAN
import dev.simbridge.server.FakeControlPhone.Companion.LTE
import dev.simbridge.server.FakeControlPhone.Companion.LTE_CA
import dev.simbridge.server.FakeControlPhone.Companion.NR
import dev.simbridge.server.FakeControlPhone.Companion.WCDMA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkModesTest {
    private val sim = Control.NETWORK_MODE_1
    private val phone = FakeControlPhone()
    private var engine = phone.engine()
    private val allowed get() = phone.networks.getValue(sim).allowed

    private fun set(value: Int, wait: Long = 1_000): ControlReport {
        engine.set(sim, value)
        phone.advance(wait)
        return engine.report()
    }

    private fun mode(): NetworkMode? {
        engine.networkModes()
        phone.advance(ControlEngine.FRESH_MS)
        engine.networkModes()
        phone.advance(0)
        return engine.networkModes()?.get(sim)
    }

    // ------------------------------------------------------------ Android's bits

    @Test fun generations() {
        fun of(allowed: Long, supported: Long = ALL_NETWORKS) = NetworkModes.of(SimNetwork(1, allowed, supported))
        assertEquals(NetworkMode(5, listOf(5, 4, 3, 2)), of(ALL_NETWORKS))
        assertEquals(4, of(GSM or WCDMA or LTE)?.value)
        assertEquals("one bit of a generation is enough", 4, of(1L or 4L or LTE_CA)?.value)
        assertEquals(2, of(GSM or IWLAN)?.value)
        assertEquals("only 4G is another choice", 0, of(LTE)?.value)
        assertEquals("5G without 4G", 0, of(GSM or WCDMA or NR)?.value)
        assertEquals("nothing that is known", 0, of(0)?.value)
        assertEquals("a phone without 5G and 3G", NetworkMode(4, listOf(4, 2)), of(ALL_NETWORKS, GSM or LTE))
        assertNull("nothing to choose", of(ALL_NETWORKS, LTE))
        assertNull(of(ALL_NETWORKS, 0))
    }

    @Test fun theBitsOfAChoice() {
        val cdma = 0x28L
        val now = SimNetwork(1, ALL_NETWORKS or cdma, ALL_NETWORKS)
        assertEquals(GSM or WCDMA or LTE or LTE_CA or IWLAN or cdma, NetworkModes.allowed(4, now))
        assertEquals(GSM or IWLAN or cdma, NetworkModes.allowed(2, now))
        for (none in listOf(-1, 0, 1, 6)) assertNull(NetworkModes.allowed(none, now))
        assertNull("not on this phone", NetworkModes.allowed(5, now.copy(supported = GSM or WCDMA or LTE)))
        for (mode in 2..5) assertEquals(mode, NetworkModes.of(now.copy(allowed = NetworkModes.allowed(mode, now)!!))?.value)
    }

    // ------------------------------------------------------------ changing it

    @Test fun changedAndReadBack() {
        assertNull("not read yet", engine.networkModes())
        assertEquals(NetworkMode(5, listOf(5, 4, 3, 2)), mode())
        val report = set(4)
        assertTrue(report.working.isEmpty() && report.failed.isEmpty())
        assertEquals(4, NetworkModes.of(phone.networks.getValue(sim))?.value)
        assertEquals(4, engine.networkModes()?.get(sim)?.value)
        assertTrue(report.undo[sim] in 55..60)
        assertNull("no SIM there", engine.networkModes()?.get(Control.NETWORK_MODE_2))
        assertEquals(Reason.NOT_ON_THIS_PHONE, engine.run {
            set(Control.NETWORK_MODE_2, 4)
            phone.advance(1_000)
            report().failed[Control.NETWORK_MODE_2]
        })
    }

    @Test fun whatItIsAlreadyIsNotWritten() {
        set(5)
        assertTrue(phone.allowedNetworks.isEmpty())
        assertNull(phone.file)
    }

    @Test fun theNextWayWhenOneIsRefusedOrDoesNothing() {
        phone.refusedNetworks += 0
        assertTrue(set(4, 5_000).failed.isEmpty())
        assertEquals(listOf(0, 1), phone.allowedNetworks.map { it.second })
        phone.refusedNetworks += 1
        assertEquals(Reason.NOT_ALLOWED, set(3, 10_000).failed[sim])
        assertEquals(4, NetworkModes.of(phone.networks.getValue(sim))?.value)
    }

    @Test fun whatIsNotReadBackDidNotHappen() {
        phone.idleNetworks += listOf(0, 1)
        assertEquals(Reason.FAILED, set(4, 20_000).failed[sim])
        assertNull("nothing to take back", phone.file)
        assertEquals(ALL_NETWORKS, allowed)
    }

    @Test fun notInACall() {
        phone.call = true
        assertEquals(Reason.IN_A_CALL, set(4).failed[sim])
        assertTrue(phone.allowedNetworks.isEmpty())
    }

    // ------------------------------------------------------------ the net

    @Test fun withoutAnIphoneItIsTakenBackAfterAMinute() {
        set(4)
        phone.advance(50_000)
        assertEquals(4, mode()?.value)
        phone.advance(20_000)
        assertEquals(ALL_NETWORKS, allowed)
        assertEquals(Reason.UNDONE, engine.report().failed[sim])
        assertEquals(5, mode()?.value)
        assertNull(phone.file)
        phone.advance(300_000)
        assertEquals("and that is all", 2, phone.allowedNetworks.size)
    }

    @Test fun anIphoneAfterItIsTheProof() {
        set(4)
        engine.seen()
        phone.advance(1_000)
        assertTrue("too early", engine.report().undo.isNotEmpty())
        phone.advance(5_000)
        assertTrue(engine.seen().undo.isEmpty())
        phone.advance(200_000)
        assertEquals(4, mode()?.value)
        assertNull(phone.file)
        assertTrue(phone.due.isEmpty())
    }

    @Test fun withoutServiceItIsTakenBackAfterTwoMinutes() {
        set(2)
        phone.service = false
        phone.advance(6_000)
        engine.seen()
        phone.advance(100_000)
        assertEquals("not yet", 2, mode()?.value)
        phone.advance(20_000)
        assertEquals(ALL_NETWORKS, allowed)
        assertEquals(Reason.NO_SERVICE, engine.report().failed[sim])
    }

    @Test fun serviceOfBeforeProvesNothing() {
        set(2)
        phone.advance(10_000) // the radio still says what it had
        engine.seen()
        phone.service = false
        phone.advance(130_000)
        assertEquals(ALL_NETWORKS, allowed)
    }

    @Test fun serviceOnceIsEnough() {
        set(2)
        phone.service = false
        phone.advance(30_000)
        engine.seen()
        phone.service = true
        phone.advance(10_000)
        phone.service = false
        phone.advance(300_000)
        assertEquals(2, mode()?.value)
    }

    @Test fun aSimThatHadNoServiceBeforeIsLeftAlone() {
        phone.service = false
        set(4)
        phone.advance(6_000)
        engine.seen()
        phone.advance(300_000)
        assertEquals(4, mode()?.value)
    }

    @Test fun withTheRadioOffItCannotBeTold() {
        set(4)
        phone.service = null
        phone.advance(6_000)
        engine.seen()
        phone.advance(300_000)
        assertEquals(4, mode()?.value)
        assertTrue(phone.due.isEmpty())
    }

    @Test fun notDuringACallButAfterIt() {
        set(4)
        phone.call = true
        phone.advance(100_000)
        assertEquals(4, mode()?.value)
        phone.call = false
        phone.advance(6_000)
        assertEquals(ALL_NETWORKS, allowed)
    }

    @Test fun twoChangesAreTakenBackTogether() {
        set(4)
        phone.advance(30_000)
        set(3)
        phone.advance(66_000)
        assertEquals(ALL_NETWORKS, allowed)
    }

    @Test fun theUsersOwnWayBackNeedsNoProof() {
        set(4)
        phone.advance(2_000)
        assertTrue(set(5).undo.isEmpty())
        assertNull(phone.file)
        phone.advance(200_000)
        assertEquals(5, mode()?.value)
    }

    @Test fun whatSomebodyChoseOnThePhoneStays() {
        set(4)
        phone.networks[sim] = phone.networks.getValue(sim).copy(allowed = WCDMA)
        phone.advance(200_000)
        assertEquals(WCDMA, allowed)
        assertNull(phone.file)
    }

    @Test fun anotherSimIsNotTouched() {
        set(4)
        phone.networks[sim] = SimNetwork(9, GSM or WCDMA or LTE, ALL_NETWORKS)
        phone.advance(200_000)
        assertEquals(1, phone.allowedNetworks.size)
    }

    @Test fun itHoldsWhenTheServerStartsAgain() {
        set(4)
        phone.due.clear()
        engine = phone.engine().also { it.recover() }
        phone.advance(70_000)
        assertEquals(ALL_NETWORKS, allowed)
        assertEquals(Reason.UNDONE, engine.report().failed[sim])
    }

    @Test fun afterARestartWhatWasNotProvenIsUndoneAndTheServiceIsWaitedForAnew() {
        set(4)
        phone.due.clear()
        phone.boot++
        phone.now = 50_000
        engine = phone.engine().also { it.recover() }
        phone.advance(1_000)
        assertEquals(ALL_NETWORKS, allowed)

        set(4)
        phone.advance(6_000)
        engine.seen()
        phone.advance(0)
        phone.due.clear()
        phone.boot++
        phone.now = 50_000
        phone.service = false
        engine = phone.engine().also { it.recover() }
        phone.advance(60_000)
        assertEquals("the radio has just begun", 4, NetworkModes.of(phone.networks.getValue(sim))?.value)
        phone.service = true
        phone.advance(10_000)
        assertNull(phone.file)
    }

    @Test fun theServerEndsAndLeavesNothingUnproven() {
        set(4)
        engine.end()
        assertEquals(ALL_NETWORKS, allowed)
        assertNull(phone.file)
    }

    @Test fun onDisk() {
        val record = ControlRecord(nets = mapOf(sim to ControlRecord.Net(7, ALL_NETWORKS, GSM, 12, null, true), Control.NETWORK_MODE_2 to ControlRecord.Net(8, 1, 2, null, 99, false)))
        assertEquals(record to "boot", ControlRecord.decode(record.encode("boot")))
        assertEquals(emptyMap<Control, ControlRecord.Net>(), ControlRecord.decode("simbridge-controls-1 b\nnet WIFI 1 2 3 4 5 true\nnet NETWORK_MODE_1 x 2 3 4 5 true\n")?.first?.nets)
    }

    @Test fun onTheWire() {
        val modes = mapOf(sim to NetworkMode(5, listOf(5, 4, 3, 2)), Control.NETWORK_MODE_2 to NetworkMode(0, listOf(4, 2)))
        val payload = ControlReport.encodeModes(modes)
        assertTrue(payload.size in MsgType.NETWORK_MODES_OK.payload)
        assertEquals(modes, ControlReport.decodeModes(payload))
        assertEquals("read, and there are none", emptyMap<Control, NetworkMode>(), ControlReport.decodeModes(ControlReport.encodeModes(emptyMap())))
        assertNull(ControlReport.decodeModes(ControlReport.encodeModes(null)))
        for (bad in listOf("read=1\nnetwork_mode_1=x 5", "read=1\nnetwork_mode_1=5", "read=1\nnetwork_mode_1=5 4,x")) {
            assertThrows(bad, WireException::class.java) { ControlReport.decodeModes(bad.toByteArray()) }
        }
    }
}
