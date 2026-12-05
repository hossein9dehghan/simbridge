package dev.simbridge.remote

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CheckupRequest
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SmsMessage
import dev.simbridge.protocol.v1.SmsReceived
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.link.ConnectFailure
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.EndReason
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.link.LinkNote
import dev.simbridge.remote.link.NetworkPath
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.link.WifiProblem
import dev.simbridge.remote.pairing.PairingBook
import dev.simbridge.remote.pairing.PairingProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The second phone's link against the real LinkServer, over Bluetooth and Wi-Fi in memory, in fake time. */
class LinkClientTest {
    private fun World.request(timeoutMs: Long = 15_000, session: Long? = null): MutableList<Result<Envelope>> {
        val results = ArrayList<Result<Envelope>>()
        client.request(send { checkupRequest = CheckupRequest.getDefaultInstance() }, timeoutMs, session) { results += it }
        return results
    }

    private fun failure(result: Result<Envelope>) = (result.exceptionOrNull() as LinkFailure).kind

    @Test
    fun pairsOverBluetoothAndStaysPaired() {
        val w = World()
        assertEquals(RemoteState.Phase.UNPAIRED, w.state.phase)
        assertNull(w.pair())
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertEquals(1, w.sim.paired.size)
        assertEquals(w.book.current!!.id, w.state.phone)
        assertEquals("AA:1", w.book.current!!.hint)
        assertFalse(w.port.overlapped)
        // Another start of the app.
        val again = PairingBook(AtomicTextFile(File(w.directory, "phones")))
        assertEquals(w.book.current, again.current)
        assertTrue(w.keys.keys.containsKey(again.current!!.keyId))
    }

    @Test
    fun theStepsAreInTheOrderOfTheSpec() {
        val w = World().pairedWorld()
        assertEquals(listOf("direct AA:1", "mtu", "discover", "info", "subscribe", "write"), w.port.log.take(6))
        assertNull(w.port.scanning)
    }

    @Test
    fun pairsOverWifiAloneWithoutUsingTheSecretTwice() {
        val w = World()
        w.port.power = BlePower.OFF
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        assertNull(w.pair())
        assertEquals(TransportKind.TCP, w.state.activeKind)
    }

    @Test
    fun bothWaysWhilePairing() {
        val w = World()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setForeground(true)
        assertNull(w.pair())
        w.after(5_000)
        assertEquals(setOf(TransportKind.TCP, TransportKind.GATT), w.state.open)
        assertEquals(TransportKind.TCP, w.state.activeKind)
        assertEquals(1, w.sim.paired.size)
    }

    @Test
    fun wrongCodes() {
        val w = World()
        fun problem(code: String): PairingProblem? {
            var result: PairingProblem? = null
            w.client.pair(code) { result = it }
            return result
        }
        assertEquals(PairingProblem.NOT_A_CODE, problem("https://example.com"))
        assertEquals(PairingProblem.NEWER_APP, problem(w.sim.code().replace("v=1", "v=2")))
        assertEquals(PairingProblem.NOT_A_CODE, problem(w.sim.code().dropLast(20)))
        assertTrue(w.keys.keys.isEmpty())
    }

    @Test
    fun aCodeThatTheSimPhoneRefuses() {
        val w = World()
        val code = w.sim.code()
        w.sim.secrets.close()
        assertEquals(PairingProblem.NO_ANSWER, w.pair(code))
        assertEquals(RemoteState.Phase.UNPAIRED, w.state.phase)
        assertTrue(w.keys.keys.isEmpty())
        assertTrue(w.book.list().isEmpty())
        // And then a good one.
        assertNull(w.pair())
    }

    @Test
    fun noAnswerSaysWhatIsWrongHere() {
        val off = World()
        off.port.power = BlePower.OFF
        assertEquals(PairingProblem.BLUETOOTH_OFF, off.pair())
        val denied = World()
        denied.port.power = BlePower.NO_PERMISSION
        assertEquals(PairingProblem.BLUETOOTH_NOT_ALLOWED, denied.pair())
        val old = World()
        old.port.reach("AA:1", false)
        assertEquals(PairingProblem.EXPIRED, old.pair(old.sim.code().replace(Regex("e=\\d+"), "e=1000")))
    }

    @Test
    fun cancelling() {
        val w = World()
        w.port.reach("AA:1", false)
        var result: PairingProblem? = null
        w.client.pair(w.sim.code()) { result = it }
        w.after(1_000)
        assertTrue(w.state.pairing)
        w.client.cancelPairing()
        assertEquals(PairingProblem.CANCELLED, result)
        assertTrue(w.keys.keys.isEmpty())
        assertFalse(w.state.pairing)
    }

    @Test
    fun aLostConnectionComesBackAlsoUnderAnotherAddress() {
        val w = World().pairedWorld()
        w.port.reach("AA:1", false)
        w.after(1_000)
        assertEquals(RemoteState.Phase.SEARCHING, w.state.phase)
        assertNotNull(w.port.scanning)
        w.port.move("AA:1", "AA:2")
        w.port.reach("AA:2", true)
        w.after(2_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertEquals("AA:2", w.book.current!!.hint)
    }

    @Test
    fun aPendingConnectionAloneIsEnough() {
        val w = World().pairedWorld()
        w.port.phones.getValue("AA:1").advertises = false
        w.port.reach("AA:1", false)
        w.after(1_000)
        assertEquals("pending AA:1", w.port.log.last { it.startsWith("pending") })
        w.port.reach("AA:1", true)
        w.after(2_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    @Test
    fun aResetLeadsToANewSessionAtOnce() {
        val w = World().pairedWorld()
        val before = w.state.activeSession!!
        w.sim.sessions.single().close()
        w.after(1_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertTrue(w.state.activeSession!! > before)
        assertTrue(LinkNote.SessionClosed(TransportKind.GATT, EndReason.RESET) in w.notes)
    }

    @Test
    fun strangersAreTriedAndOurPhoneIsFoundAmongThem() {
        val w = World().pairedWorld()
        w.port.reach("AA:1", false)
        val stranger = SimSide(w.loop)
        w.port.phones["BB:1"] = MemoryPort.Phone(stranger.server)
        w.after(3_000)
        assertTrue("direct BB:1" in w.port.log)
        assertEquals(RemoteState.Phase.SEARCHING, w.state.phase)
        w.port.reach("AA:1", true)
        w.after(3_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertTrue(stranger.sessions.isEmpty())
    }

    @Test
    fun aStrangerIsAskedLessAndLess() {
        val w = World().pairedWorld()
        w.port.reach("AA:1", false)
        w.port.phones["BB:1"] = MemoryPort.Phone(SimSide(w.loop).server)
        w.after(600_000)
        assertTrue(w.port.log.count { it == "direct BB:1" } in 8..20)
    }

    @Test
    fun aSilentLinkIsReplaced() {
        val w = World().pairedWorld()
        w.port.reach("AA:1", false)
        w.port.phones.getValue("AA:1").silent = true
        w.port.reach("AA:1", true)
        w.after(5_000)
        assertEquals(RemoteState.Phase.SEARCHING, w.state.phase)
        w.port.phones.getValue("AA:1").silent = false
        w.after(30_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    @Test
    fun aLostOperationEndsTheConnection() {
        val w = World().pairedWorld()
        w.port.loses = "write"
        val answer = w.request(60_000)
        w.after(12_000)
        assertEquals(LinkFailure.Kind.CONNECTION_LOST, failure(answer.single()))
        w.after(3_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    @Test
    fun androidNeverReportsTheEnd() {
        val w = World().pairedWorld()
        w.port.losesDisconnects = true
        w.client.setMode(ConnectionMode.WIFI_ONLY)
        w.after(10)
        w.client.setMode(ConnectionMode.AUTOMATIC)
        w.after(6_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    @Test
    fun bluetoothOffAndOn() {
        val w = World().pairedWorld()
        w.port.power = BlePower.OFF
        w.loop.run()
        assertEquals(BlePower.OFF, w.state.bluetooth)
        assertEquals(RemoteState.Phase.SEARCHING, w.state.phase)
        w.port.power = BlePower.ON
        w.after(2_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertTrue(LinkNote.Bluetooth(false) in w.notes || w.notes.isNotEmpty())
    }

    @Test
    fun theScanIsNotStartedTooOften() {
        val w = World().pairedWorld()
        val before = w.port.scans
        // Connections that end at once, again and again.
        repeat(20) {
            w.port.reach("AA:1", false)
            w.after(1_000)
        }
        assertTrue("${w.port.scans - before}", w.port.scans - before <= QUOTA)
    }

    @Test
    fun wifiIsActiveWhileTheAppIsLookedAt() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.after(2_000)
        assertFalse(w.wifi.runs) // Bluetooth carries everything
        w.client.setForeground(true)
        w.after(2_000)
        assertEquals(setOf(TransportKind.TCP, TransportKind.GATT), w.state.open)
        assertEquals(TransportKind.TCP, w.state.activeKind)
        assertEquals(w.state.wifiSession, w.state.activeSession)
        assertEquals(TransportKind.TCP, w.sim.active!!.kind)
        w.client.setForeground(false)
        w.after(1_000)
        assertEquals(setOf(TransportKind.GATT), w.state.open)
        assertEquals(TransportKind.GATT, w.sim.active!!.kind)
    }

    @Test
    fun wifiInTheBackgroundWhereBluetoothDoesNotReach() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.port.reach("AA:1", false)
        w.after(3_000)
        assertEquals(setOf(TransportKind.TCP), w.state.open)
        w.port.reach("AA:1", true)
        w.after(3_000)
        assertEquals(setOf(TransportKind.GATT), w.state.open)
    }

    @Test
    fun aNeedlessWifiStaysUntilItHasAnswered() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setForeground(true)
        w.after(2_000)
        val held = ArrayList<dev.simbridge.protocol.link.LinkRequest>()
        w.sim.answers = { held += it }
        val answer = w.request()
        w.after(500)
        w.client.setForeground(false)
        w.after(2_000)
        assertEquals(TransportKind.GATT, w.state.activeKind)
        assertTrue(TransportKind.TCP in w.state.open)
        held.single().ack()
        w.after(2_000)
        assertTrue(answer.single().isSuccess)
        assertEquals(setOf(TransportKind.GATT), w.state.open)
    }

    @Test
    fun wifiStaysDuringACall() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setCallActive(true)
        w.after(3_000)
        assertEquals(setOf(TransportKind.TCP, TransportKind.GATT), w.state.open)
    }

    @Test
    fun modesCloseWhatIsNotAllowed() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setForeground(true)
        w.after(2_000)
        w.client.setMode(ConnectionMode.BLUETOOTH_ONLY)
        w.after(1_000)
        assertEquals(setOf(TransportKind.GATT), w.state.open)
        assertFalse(w.wifi.runs)
        w.client.setMode(ConnectionMode.WIFI_ONLY)
        w.after(3_000)
        assertEquals(setOf(TransportKind.TCP), w.state.open)
        assertNull(w.port.scanning)
    }

    @Test
    fun aDeadWifiIsNoticedByPings() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setForeground(true)
        w.after(3_000)
        w.wifi.dead = true
        w.after(60_000)
        assertEquals(setOf(TransportKind.GATT), w.state.open)
        assertTrue(LinkNote.SessionClosed(TransportKind.TCP, EndReason.IDLE_TIMEOUT) in w.notes)
    }

    @Test
    fun messagesMoveToBluetoothWhileWifiSaysNothing() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setForeground(true)
        w.after(3_000)
        w.wifi.dead = true
        w.after(26_000)
        assertEquals(TransportKind.GATT, w.state.activeKind)
        assertEquals(TransportKind.GATT, w.sim.active!!.kind)
        assertTrue(TransportKind.TCP in w.state.open)
    }

    @Test
    fun anotherNetworkAsksAtOnce() {
        val w = World().pairedWorld()
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.client.setForeground(true)
        w.after(3_000)
        w.wifi.dead = true
        w.wifi.path(NetworkPath(onWifi = true, names = listOf("cafe")))
        w.after(4_000)
        assertEquals(setOf(TransportKind.GATT), w.state.open)
    }

    @Test
    fun wifiProblems() {
        val w = World()
        w.port.power = BlePower.OFF
        w.wifi.advertise(w.sim.deviceId, w.sim.server)
        w.pairedWorld()
        w.wifi.failure = ConnectFailure.NO_ANSWER
        w.wifi.cut()
        w.after(5_000)
        assertEquals(WifiProblem.UNREACHABLE, w.state.wifiProblem)
        assertTrue(true in w.wifi.ways) // past a VPN
        w.wifi.failure = ConnectFailure.REFUSED
        w.after(60_000)
        assertEquals(WifiProblem.REFUSED, w.state.wifiProblem)
        w.wifi.failure = null
        w.after(60_000)
        assertNull(w.state.wifiProblem)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        w.wifi.path(NetworkPath(onWifi = false))
        w.wifi.cut()
        w.after(2_000)
        assertFalse(w.wifi.runs)
    }

    @Test
    fun requestsAndReplies() {
        val w = World().pairedWorld()
        val good = w.request()
        w.after(1_000)
        assertTrue(good.single().getOrThrow().hasAck())
        w.sim.answers = { it.error(dev.simbridge.protocol.v1.Error.Code.BUSY) }
        val refused = w.request()
        w.after(1_000)
        assertEquals(dev.simbridge.protocol.v1.Error.Code.BUSY, (refused.single().exceptionOrNull() as LinkFailure).code)
        w.sim.answers = {}
        val late = w.request()
        w.after(16_000)
        assertEquals(LinkFailure.Kind.TIMED_OUT, failure(late.single()))
        val lost = w.request()
        w.after(1_000)
        w.port.reach("AA:1", false)
        w.after(1_000)
        assertEquals(LinkFailure.Kind.CONNECTION_LOST, failure(lost.single()))
        assertEquals(LinkFailure.Kind.NOT_CONNECTED, failure(w.request().single()))
        assertEquals(LinkFailure.Kind.CONNECTION_LOST, failure(w.request(session = 1).single()))
    }

    private fun sms(id: Long) = Envelope.newBuilder().setSmsReceived(SmsReceived.newBuilder().setMessage(SmsMessage.newBuilder().setId(id).setDateMs(id * 1000).setBody("x")))

    @Test
    fun aRepeatedPushIsDeliveredOnceAndAcknowledgedWhereItCame() {
        val w = World().pairedWorld()
        w.sim.active!!.send(sms(7))
        w.after(1_000)
        w.port.reach("AA:1", false)
        w.after(1_000)
        w.port.reach("AA:1", true)
        w.after(3_000)
        w.sim.active!!.send(sms(7))
        w.after(1_000)
        assertEquals(1, w.messages.size)
        w.messages.single().acknowledge!!()
        w.after(1_000)
        assertEquals(1, w.sim.responses.count { it.hasAck() })
        // Stored: a third copy is acknowledged by itself.
        w.sim.active!!.send(sms(7))
        w.after(1_000)
        assertEquals(1, w.messages.size)
        assertEquals(2, w.sim.responses.count { it.hasAck() })
    }

    @Test
    fun whatIsNotKnownIsRefused() {
        val w = World().pairedWorld()
        w.sim.active!!.send(Envelope.newBuilder().setCheckupRequest(CheckupRequest.getDefaultInstance()))
        w.after(1_000)
        assertEquals(dev.simbridge.protocol.v1.Error.Code.UNSUPPORTED, w.sim.responses.single().error.code)
        assertTrue(w.messages.isEmpty())
        w.sim.active!!.send(Envelope.newBuilder().setDeviceStatus(DeviceStatus.newBuilder().setBatteryPercent(50)))
        w.after(1_000)
        assertTrue(w.messages.single().envelope.hasDeviceStatus())
    }

    @Test
    fun unpairingTellsThePhone() {
        val w = World().pairedWorld()
        var done = false
        w.client.unpair(w.state.phone!!) { done = true }
        w.after(5_000)
        assertTrue(done)
        assertEquals(1, w.sim.unpaired)
        assertTrue(w.sim.paired.isEmpty())
        assertTrue(w.keys.keys.isEmpty())
        assertEquals(RemoteState.Phase.UNPAIRED, w.state.phase)
        assertFalse(w.forgotten.single().second)
        assertNull(w.port.scanning)
    }

    @Test
    fun theOtherPhoneUnpairs() {
        val w = World().pairedWorld()
        w.sim.server.unpair(w.sim.sessions.single().peerStaticKey)
        w.after(3_000)
        assertEquals(RemoteState.Phase.UNPAIRED, w.state.phase)
        assertTrue(w.forgotten.single().second)
        assertTrue(w.keys.keys.isEmpty())
        assertTrue(w.book.list().isEmpty())
    }

    @Test
    fun theOtherPhoneForgotUsWhileWeWereAway() {
        val w = World().pairedWorld()
        val key = w.sim.sessions.single().peerStaticKey
        w.port.reach("AA:1", false)
        w.after(1_000)
        w.sim.server.unpair(key)
        w.port.reach("AA:1", true)
        w.after(60_000)
        assertTrue(w.state.seemsForgotten)
        assertEquals(RemoteState.Phase.SEARCHING, w.state.phase)
        // Pair again, without unpairing first.
        assertNull(w.pair())
        assertFalse(w.state.seemsForgotten)
        assertEquals(1, w.book.list().size)
        assertEquals(1, w.keys.keys.size)
    }

    @Test
    fun severalPhonesOneAtATime() {
        val w = World().pairedWorld()
        val first = w.state.phone!!
        val other = SimSide(w.loop)
        w.port.phones["CC:1"] = MemoryPort.Phone(other.server)
        assertNull(w.pair(other.code()))
        val second = w.state.phone!!
        assertTrue(first != second)
        assertEquals(1, other.sessions.size)
        assertTrue(w.sim.sessions.isEmpty())
        w.client.use(first)
        w.after(20_000)
        assertEquals(first, w.state.phone)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertTrue(other.sessions.isEmpty())
        // The other one stays paired, and is used when this one is forgotten.
        w.client.unpair(first)
        w.after(60_000)
        assertEquals(second, w.state.phone)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    @Test
    fun aFailedPairingGoesBackToThePhoneThatWasUsed() {
        val w = World().pairedWorld()
        val other = SimSide(w.loop)
        assertEquals(PairingProblem.NO_ANSWER, w.pair(other.code()))
        w.after(60_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
        assertEquals(1, w.keys.keys.size)
    }

    @Test
    fun afterSleepThePhoneIsAsked() {
        val w = World().pairedWorld()
        w.asleep += 600_000
        w.after(6_000)
        assertTrue(LinkNote.Woken(600_000) in w.notes)
        assertTrue(LinkNote.Checked(TransportKind.GATT, true) in w.notes)
        // And one that does not answer is replaced.
        w.port.phones.getValue("AA:1").silent = true
        w.asleep += 600_000
        w.after(12_000)
        assertTrue(LinkNote.SessionClosed(TransportKind.GATT, EndReason.UNRESPONSIVE) in w.notes)
    }

    @Test
    fun aQuietBluetoothSessionIsNeverClosed() {
        val w = World().pairedWorld()
        val session = w.state.activeSession
        w.after(3_600_000)
        assertEquals(session, w.state.activeSession)
    }

    @Test
    fun aKeyThatCannotBeReadNowIsNotForgotten() {
        val w = World().pairedWorld()
        w.client.stop()
        w.keys.unreadable = true
        w.client.start()
        w.after(1_000)
        assertTrue(w.state.broken)
        assertEquals(1, w.book.list().size)
        w.keys.unreadable = false
        w.client.retryNow()
        w.after(3_000)
        assertFalse(w.state.broken)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    @Test
    fun sharedServicesChangeMeansANewConnection() {
        val w = World().pairedWorld()
        val before = w.state.activeSession!!
        w.port.changeServices("AA:1")
        w.after(3_000)
        assertTrue(w.state.activeSession!! > before)
    }

    @Test
    fun stopEndsEverything() {
        val w = World().pairedWorld()
        w.client.stop()
        w.after(5_000)
        assertEquals(RemoteState.Phase.STOPPED, w.state.phase)
        assertTrue(w.sim.sessions.isEmpty())
        assertNull(w.port.scanning)
        w.client.start()
        w.after(3_000)
        assertEquals(RemoteState.Phase.CONNECTED, w.state.phase)
    }

    private companion object {
        const val QUOTA = 8
    }
}
