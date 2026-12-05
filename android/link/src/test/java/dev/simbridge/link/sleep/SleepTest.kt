package dev.simbridge.link.sleep

import android.bluetooth.BluetoothGatt
import dev.simbridge.link.LinkState
import dev.simbridge.link.ble.BleRadio
import dev.simbridge.link.ble.BleUuids
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.link.sms
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogSyncRequest
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SendSms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** `transport.md`, "Sleeping phones", on a phone that sleeps whenever nothing keeps it awake. */
class SleepTest {
    private val w = SleepWorld()
    private val cpu = w.cpu

    // ------------------------------------------------------------ an intact link

    @Test
    fun `hours of sleep, then an SMS`() {
        val iphone = w.connected()
        val session = iphone.session
        for (hours in listOf(1, 8, 48)) {
            cpu.pass(hours * 3_600_000L)
            w.wakeUps(hours)
            val before = cpu.elapsed
            w.smsArrives(hours.toLong())
            cpu.pass(1_000)
            assertEquals(hours.toLong(), iphone.sms.last())
            assertTrue(cpu.elapsed - before <= 1_000)
            w.assertQuiet()
        }
        assertSame("the same session all the time", session, iphone.session)
        assertEquals(1, w.count(LinkEvent.SESSION_OPENED))
        assertEquals(0, w.count(LinkEvent.SESSION_CLOSED))
        assertEquals(3, w.broadcastsDone)
        assertTrue(w.stack.cancelled.isEmpty())
    }

    @Test
    fun `an idle session keeps nothing awake and sends nothing`() {
        val iphone = w.connected()
        w.assertQuiet()
        val (locks, uptime, sent) = Triple(cpu.acquired, cpu.uptime, w.stack.notified.size)
        cpu.pass(24 * 3_600_000)
        assertEquals(Triple(locks, uptime, sent), Triple(cpu.acquired, cpu.uptime, w.stack.notified.size))
        cpu.screenOn(3_600_000)
        cpu.pass(3_600_000)
        assertEquals("also awake", sent, w.stack.notified.size)
        assertNotNull(iphone.session)
    }

    @Test
    fun `a message that Android stores late is found without anything else waking the phone`() {
        val iphone = w.connected()
        cpu.pass(3_600_000)
        w.smsArrives(1, rowAfterMs = 4_000)
        cpu.pass(6_000)
        assertEquals(listOf(1L), iphone.sms)
        w.assertQuiet()
    }

    @Test
    fun `a call after hours of sleep, its end, and its row in the log`() {
        val iphone = w.connected()
        iphone.session!!.send { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }
        cpu.pass(5 * 3_600_000)
        cpu.wakeUp { w.onHub { w.phone.ring() } }
        cpu.pass(1_000)
        assertEquals(listOf(CallState.State.RINGING), iphone.session!!.received.filter { it.hasCallState() }.map { it.callState.state })
        cpu.pass(20_000)
        cpu.wakeUp { w.onHub { w.phone.finish(1, CallState.EndReason.MISSED) } }
        cpu.outside(2_500) { w.callLog.add(CallLogEntry.Type.MISSED, cpu.elapsed) } // and Android does not say so
        cpu.pass(7_000)
        assertEquals(CallState.State.ENDED, iphone.session!!.received.last { it.hasCallState() }.callState.state)
        assertEquals(1, iphone.session!!.received.count { it.hasCallLogPage() && it.inReplyTo == 0L })
        w.assertQuiet()
    }

    @Test
    fun `a request of the iPhone is carried out and answered, its result reported`() {
        val iphone = w.connected()
        cpu.pass(3_600_000)
        iphone.session!!.send { sendSms = SendSms.newBuilder().setClientMessageId("c-1").setAddress("+15550100").setBody("x").build() }
        cpu.pass(500)
        assertEquals(1, w.sender.sent.size)
        assertTrue(iphone.session!!.received.any { it.hasAck() })
        w.assertQuiet()
        cpu.wakeUp { w.hub.onPartSent(w.sender.sent.single().token, 0, 0, null) }
        cpu.pass(500)
        assertEquals(2, iphone.session!!.received.count { it.hasSmsStatus() })
        w.assertQuiet()
    }

    @Test
    fun `tones are not stretched by sleep`() {
        val iphone = w.connected()
        cpu.wakeUp { w.onHub { w.phone.ring() } }
        cpu.pass(500)
        val id = iphone.session!!.received.last { it.hasCallState() }.callState.callId
        iphone.session!!.send { answerCall = dev.simbridge.protocol.v1.AnswerCall.newBuilder().setCallId(id).build() }
        cpu.pass(5_000)
        assertEquals(CallState.State.ACTIVE, iphone.session!!.received.last { it.hasCallState() }.callState.state)
        iphone.session!!.send { sendDtmf = dev.simbridge.protocol.v1.SendDtmf.newBuilder().setCallId(id).setDigits("12345678").build() }
        cpu.pass(200)
        val begun = cpu.uptime
        cpu.pass(2_100)
        assertTrue("awake for the tones", cpu.uptime - begun > 1_500)
        w.assertQuiet()
    }

    // ------------------------------------------------------------ the iPhone is away

    @Test
    fun `what came while the iPhone was away is sent when it is back, calls first`() {
        val iphone = w.connected()
        iphone.away = true
        iphone.lose(heard = true)
        cpu.pass(3_600_000)
        w.smsArrives(1)
        cpu.pass(3_600_000)
        w.assertQuiet()
        cpu.wakeUp { w.onHub { w.phone.ring() } }
        cpu.pass(2_000)
        iphone.away = false
        cpu.pass(3_000)
        val got = iphone.session!!.received.map { it.payloadCase }
        assertEquals(Envelope.PayloadCase.CALL_SNAPSHOT, got.first())
        assertEquals(1, iphone.session!!.received.first().callSnapshot.callsCount)
        assertEquals(listOf(1L), iphone.sms)
        w.assertQuiet()
    }

    @Test
    fun `the iPhone comes back with a new address, and with the old one`() {
        for (same in listOf(false, true)) {
            val iphone = w.connected("x$same")
            iphone.sameAddress = same
            repeat(3) {
                iphone.lose(heard = true)
                cpu.pass(3_000)
                assertNotNull(iphone.session)
                cpu.pass(900_000)
            }
        }
        w.smsArrives(7)
        cpu.pass(1_000)
        assertTrue(w.stack.cancelled.isEmpty())
        w.assertQuiet()
        assertTrue("sessions ended because the links did", w.history.entries().filter { it.event == LinkEvent.SESSION_CLOSED }.all { it.end == SessionEnd.PEER })
    }

    /** The disconnect of the old connection must not hit the new one, which is there before our queue got to it. */
    @Test
    fun `a quick return with the same address is not disconnected`() {
        val iphone = w.connected()
        iphone.sameAddress = true
        iphone.lose(heard = true)
        cpu.pass(3_000)
        val c = iphone.conn!!
        cpu.wakeUp { // both news in one go
            w.stack.server!!.onDisconnected(c.address)
            w.stack.server!!.onConnected(c.address)
        }
        cpu.pass(10_000)
        assertTrue(w.stack.cancelled.isEmpty())
        assertEquals(0, w.count(LinkEvent.SERVER_REOPENED))
    }

    // ------------------------------------------------------------ it vanished and nobody said so

    @Test
    fun `a central that vanished costs 20 awake seconds, then everything is sent on the next session`() {
        val iphone = w.connected()
        cpu.pass(3_600_000)
        iphone.away = true
        iphone.lose(heard = false)
        val ghost = w.stack.conns.keys.single()
        cpu.pass(3_600_000)
        w.smsArrives(1)
        cpu.pass(19_000)
        assertEquals(1, w.server.controlSessions().size)
        cpu.pass(2_000)
        assertEquals(0, w.server.controlSessions().size)
        assertEquals(SessionEnd.NO_ACK, w.history.entries().last { it.event == LinkEvent.SESSION_CLOSED }.end)
        assertArrayEquals(byteArrayOf(0), w.stack.notified.last())
        cpu.pass(6_000)
        assertTrue(ghost in w.stack.cancelled)
        assertEquals(1, w.count(LinkEvent.SERVER_REOPENED))
        w.assertQuiet()
        iphone.away = false
        cpu.pass(3_000)
        assertEquals(listOf(1L), iphone.sms)
        assertEquals(1, w.count(LinkEvent.RESEND))
        w.assertQuiet()
    }

    @Test
    fun `its return with a new address replaces the ghost and disturbs nobody`() {
        val iphone = w.connected()
        val other = w.connected("b")
        val otherSession = other.session
        iphone.lose(heard = false)
        cpu.pass(3_000)
        assertNotNull(iphone.session)
        val now = iphone.session
        w.smsArrives(1)
        cpu.pass(30_000)
        assertEquals(listOf(1L), iphone.sms)
        assertSame(now, iphone.session)
        assertSame(otherSession, other.session)
        assertEquals(0, w.count(LinkEvent.SERVER_REOPENED))
        assertEquals(1, w.history.entries().count { it.end == SessionEnd.REPLACED })
        w.assertQuiet()
    }

    @Test
    fun `its return with the same address starts anew`() {
        val iphone = w.connected()
        iphone.sameAddress = true
        iphone.lose(heard = true)
        cpu.pass(3_000)
        w.stack.silentEnds = true
        iphone.lose(heard = true) // the callback never comes
        cpu.pass(3_000)
        assertNotNull(iphone.session)
        w.smsArrives(1)
        cpu.pass(1_000)
        assertEquals(listOf(1L), iphone.sms)
        assertTrue(w.stack.cancelled.isEmpty())
        w.assertQuiet()
    }

    // ------------------------------------------------------------ we end a session and the link stays up

    @Test
    fun `an iPhone that does not confirm is reset, and gets everything on its next session`() {
        val iphone = w.connected()
        iphone.session!!.acks = false
        w.smsArrives(1)
        cpu.pass(22_000)
        assertEquals("told by the reset", listOf(true), iphone.all.dropLast(1).map { it.gaveUp })
        cpu.pass(3_000)
        assertNotNull(iphone.session)
        assertEquals(listOf(1L, 1L), iphone.sms)
        assertEquals(0, w.count(LinkEvent.SERVER_REOPENED))
        assertEquals(1, w.count(LinkEvent.RESEND))
        w.assertQuiet()
    }

    @Test
    fun `one that ignores the reset on a link that cannot be cancelled loses the link after 5 seconds`() {
        val iphone = w.connected()
        val other = w.connected("b")
        iphone.deaf = true
        iphone.session!!.acks = false
        w.smsArrives(1)
        cpu.pass(21_000)
        assertTrue(iphone.conn!!.up)
        val old = iphone.conn
        cpu.pass(6_000)
        assertFalse(old!!.up)
        cpu.pass(4_000)
        assertNotNull(iphone.session)
        assertTrue("the other one was told", other.all.first().gaveUp)
        assertNotNull("and is back", other.session)
        assertTrue(1L in iphone.all.last().sms && 1L in other.sms)
        assertEquals(1, w.count(LinkEvent.SERVER_REOPENED))
        w.assertQuiet()
    }

    @Test
    fun `where cancelling works nothing more is done`() {
        w.stack.cancelWorks = true
        val iphone = w.connected()
        iphone.deaf = true
        iphone.session!!.acks = false
        w.smsArrives(1)
        cpu.pass(40_000)
        assertNotNull(iphone.session)
        assertEquals(1, w.stack.opened)
        assertEquals(0, w.count(LinkEvent.SERVER_REOPENED))
        w.assertQuiet()
    }

    @Test
    fun `where cancelling works and the iPhone does not come back nothing more is done either`() {
        w.stack.cancelWorks = true
        val iphone = w.connected()
        iphone.deaf = true
        iphone.away = true
        iphone.session!!.acks = false
        w.smsArrives(1)
        cpu.pass(60_000)
        assertFalse(iphone.conn!!.up)
        assertEquals(1, w.stack.opened)
        w.assertQuiet()
    }

    @Test
    fun `a new connection of the same address proves that the old link is gone`() {
        val iphone = w.connected()
        iphone.deaf = true
        val address = iphone.conn!!.address
        w.server.controlSessions().single().close()
        cpu.pass(1_500)
        w.stack.connect(address) // the end of the old one was never heard of, and this one takes its time
        cpu.pass(10_000)
        assertEquals(1, w.stack.opened)
    }

    @Test
    fun `cancelling that comes late does not hit the next connection of the same address`() {
        for (used in listOf(false, true)) {
            val w = SleepWorld()
            val iphone = w.connected()
            iphone.deaf = true
            val address = iphone.conn!!.address
            w.stack.vanished += address // the reset stays on its way
            w.server.controlSessions().single().close()
            w.cpu.pass(100)
            w.cpu.wakeUp { // all of it before our queue gets to the first
                val server = w.stack.server!!
                server.onNotificationSent(address, true)
                server.onDisconnected(address)
                server.onConnected(address)
                if (used) server.onRead(address, 1, 0, BleUuids.INFO)
            }
            w.cpu.pass(500)
            assertTrue(w.stack.cancelled.isEmpty())
        }
    }

    /** Android tells the server of a disconnect also when it only let go of the link, which the iPhone keeps. */
    @Test
    fun `a disconnect that only the server heard of does not count as the end of the link`() {
        val iphone = w.connected()
        iphone.deaf = true
        iphone.session!!.acks = false
        val old = iphone.conn!!
        w.smsArrives(1)
        cpu.pass(21_000)
        cpu.wakeUp { w.stack.server!!.onDisconnected(old.address) }
        cpu.pass(6_000)
        assertEquals(1, w.count(LinkEvent.SERVER_REOPENED))
        assertFalse(old.up)
        cpu.pass(4_000)
        assertNotNull(iphone.session)
    }

    @Test
    fun `without a session every write gets an error, and cancelling is tried again`() {
        val iphone = w.connected()
        iphone.deaf = true
        w.server.controlSessions().single().close()
        cpu.pass(100)
        w.stack.answers.clear()
        w.stack.cancelled.clear()
        val c = iphone.conn!!
        repeat(3) { w.stack.write(c.address, byteArrayOf(0x41, 1, 2)) }
        cpu.pass(100)
        w.stack.write("stranger", byteArrayOf(0xC0.toByte(), 0, 0, 0, 1, 1)) // no notifications, no handshake
        cpu.wakeUp { w.stack.server!!.onDescriptorWrite(c.address, 1, BleUuids.CCCD, false, true, 0, byteArrayOf(1, 0)) }
        cpu.wakeUp { w.stack.server!!.onRead(c.address, 1, 0, BleUuids.INFO) }
        cpu.pass(100)
        assertEquals(List(6) { BluetoothGatt.GATT_FAILURE }, w.stack.answers)
        assertTrue(w.stack.cancelled.count { it == c.address } >= 3)
    }

    @Test
    fun `turning the link off tells the iPhone and leaves nothing behind`() {
        val iphone = w.connected()
        cpu.wakeUp { w.ble.close() }
        cpu.pass(1_000)
        assertTrue(iphone.all.single().gaveUp)
        assertTrue(w.stack.notified.last().contentEquals(byteArrayOf(0)))
        assertEquals(1, w.stack.closed)
        assertEquals(SessionEnd.TURNED_OFF, w.history.entries().last { it.event == LinkEvent.SESSION_CLOSED }.end)
        assertEquals(LinkEvent.ADVERTISING_OFF, w.events().last { it != LinkEvent.SESSION_CLOSED })
        w.assertQuiet(onAir = false)
        cpu.wakeUp { w.ble.check() }
        cpu.pass(10_000)
        assertEquals("closed is closed", 1, w.stack.opened)
    }

    // ------------------------------------------------------------ several centrals, strangers

    @Test
    fun `two iPhones get everything, and the end of one is not the end of the other`() {
        val a = w.connected("a")
        val b = w.connected("b")
        cpu.pass(8 * 3_600_000)
        w.smsArrives(1)
        cpu.pass(1_000)
        assertEquals(listOf(1L) to listOf(1L), a.sms to b.sms)
        a.away = true
        a.lose(heard = true)
        val session = b.session
        cpu.pass(3_600_000)
        w.smsArrives(2)
        cpu.pass(1_000)
        assertEquals(listOf(1L, 2L), b.sms)
        assertSame(session, b.session)
        w.assertQuiet()
        a.away = false
        cpu.pass(3_000)
        assertEquals(listOf(1L, 2L), a.sms)
    }

    @Test
    fun `a stranger who connects and stays cannot make us drop the iPhone or stay awake`() {
        val iphone = w.connected()
        val session = iphone.session
        repeat(5) { i ->
            w.stack.connect("s$i")
            cpu.wakeUp { w.stack.server!!.onDescriptorWrite("s$i", 1, BleUuids.CCCD, false, true, 0, byteArrayOf(1, 0)) }
            cpu.pass(100)
        }
        w.stack.answers.clear()
        w.stack.write("s4", byteArrayOf(0xC0.toByte(), 0, 0, 0, 1, 1))
        assertEquals("refused", listOf(BluetoothGatt.GATT_FAILURE), w.stack.answers)
        cpu.pass(9_000)
        assertTrue("the handshake limit is kept by the CPU", cpu.locked)
        cpu.pass(30_000)
        assertFalse(cpu.locked)
        assertEquals(0, w.server.pendingCount)
        assertSame(session, iphone.session)
        assertEquals(0, w.count(LinkEvent.SERVER_REOPENED))
        w.assertQuiet()
        // Without any session to lose it may be done, but not again and again.
        iphone.away = true
        iphone.lose(heard = true)
        cpu.pass(1_000)
        repeat(6) { i ->
            w.stack.connect("t$i")
            cpu.wakeUp { w.stack.server!!.onRead("t$i", 1, 0, BleUuids.INFO) }
            cpu.pass(16_000)
        }
        assertEquals(2, w.count(LinkEvent.SERVER_REOPENED))
    }

    // ------------------------------------------------------------ advertising

    @Test
    fun `advertising is on while connected and after every connect and disconnect`() {
        val iphone = w.connected()
        assertTrue(w.stack.onAir)
        w.stack.connect("watch") // not ours, but it may take the advertising with it
        cpu.pass(100)
        assertTrue(w.stack.onAir)
        w.stack.onAir = false
        w.stack.down(w.stack.conns.getValue("watch"))
        cpu.pass(100)
        assertTrue(w.stack.onAir)
        iphone.lose(heard = true)
        cpu.pass(3_000)
        assertTrue(w.stack.onAir && iphone.session != null)
        assertEquals("starting anew is no news", 1, w.count(LinkEvent.ADVERTISING_ON))
        assertEquals(0, w.count(LinkEvent.ADVERTISING_OFF))
        w.assertQuiet()
    }

    @Test
    fun `a failure is tried again soon, with the CPU awake, and then at longer intervals without`() {
        for (mode in listOf(FakeStack.AdvMode.FAILS, FakeStack.AdvMode.FAILS_AT_ONCE, FakeStack.AdvMode.THROWS)) {
            val w = SleepWorld()
            w.stack.advMode = mode
            w.cpu.pass(6_000)
            assertEquals("$mode: 0, 1, 3 s", 3, w.stack.advStarts)
            assertEquals(LinkState.Bluetooth.FAILED, w.states.last())
            w.stack.advMode = FakeStack.AdvMode.OK
            w.cpu.pass(2_000)
            assertTrue(w.stack.onAir)
            assertEquals(LinkState.Bluetooth.READY, w.states.last())
            assertEquals(listOf(LinkEvent.ADVERTISING_FAILED, LinkEvent.ADVERTISING_ON), w.events().filter { "ADV" in it.name }.takeLast(2))
            w.assertQuiet()
            // Again: it must not keep the phone awake for ever, also when each start ends at once.
            w.stack.advMode = mode
            w.stack.advertisingDies(tell = true)
            w.cpu.pass(3_600_000)
            val woken = w.cpu.acquired
            w.cpu.pass(24 * 3_600_000)
            assertEquals(woken, w.cpu.acquired)
            assertFalse(w.cpu.locked)
            w.stack.advMode = FakeStack.AdvMode.OK
            w.cpu.wakeUp { w.ble.check() } // any wake-up
            w.cpu.pass(100)
            assertTrue(w.stack.onAir)
        }
    }

    @Test
    fun `advertising that the stack ends is started again, also when it ends over and over`() {
        w.connected()
        w.stack.advertisingDies(tell = true)
        cpu.pass(1_500)
        assertTrue(w.stack.onAir)
        val before = cpu.uptime
        repeat(1_400) {
            cpu.pass(710)
            w.stack.advertisingDies(tell = true)
        }
        assertTrue("awake for ${cpu.uptime - before} ms of 1000 s", cpu.uptime - before < 60_000)
    }

    @Test
    fun `when Android turns advertising off and on again by itself there is never more than one`() {
        w.connected()
        val starts = w.stack.advStarts
        w.stack.advertisingDies(tell = true)
        w.stack.advertisingRevives()
        cpu.pass(10_000)
        assertEquals("on again before we acted", starts, w.stack.advStarts)
        assertEquals(LinkEvent.ADVERTISING_ON, w.events().last())
        w.stack.advertisingDies(tell = true)
        cpu.pass(5_000)
        assertEquals("we acted", starts + 1, w.stack.advStarts)
        assertEquals("the old one was stopped", 1, w.stack.advSets)
        w.assertQuiet()
    }

    @Test
    fun `advertising that died in silence is renewed at a wake-up while nobody is connected`() {
        cpu.pass(1_000)
        w.stack.advertisingDies(tell = false)
        cpu.pass(8 * 3_600_000)
        w.smsArrives(1)
        cpu.pass(100)
        assertTrue(w.stack.onAir)
        val iphone = PocketIphone(w, "a")
        cpu.pass(3_000)
        val starts = w.stack.advStarts
        assertEquals(listOf(1L), iphone.sms)
        cpu.pass(8 * 3_600_000)
        w.smsArrives(2)
        cpu.pass(1_000)
        assertEquals("left alone with a session", starts, w.stack.advStarts)
    }

    @Test
    fun `a start that is never answered is repeated at a wake-up`() {
        w.stack.advMode = FakeStack.AdvMode.SILENT
        cpu.pass(60_000)
        w.stack.advMode = FakeStack.AdvMode.OK
        assertFalse(w.stack.onAir)
        cpu.wakeUp { w.ble.check() }
        cpu.pass(100)
        assertTrue(w.stack.onAir)
        val starts = w.stack.advStarts
        repeat(5) { cpu.wakeUp { w.ble.check() } }
        cpu.pass(100)
        assertEquals("a check is not a restart", starts, w.stack.advStarts)
    }

    // ------------------------------------------------------------ Bluetooth off and on, server failures

    @Test
    fun `Bluetooth off and on`() {
        val iphone = w.connected()
        w.stack.adapterOff()
        iphone.conn!!.let { w.stack.down(it) }
        cpu.pass(1_000)
        assertEquals(LinkState.Bluetooth.ADAPTER_OFF, w.states.last())
        assertEquals(0, w.server.controlSessions().size)
        w.smsArrives(1)
        cpu.pass(8 * 3_600_000)
        w.assertQuiet(onAir = false)
        w.stack.adapterOn()
        cpu.pass(3_000)
        assertNotNull(iphone.session)
        assertEquals(listOf(1L), iphone.sms)
        val adapter = setOf(LinkEvent.ADAPTER_ON, LinkEvent.ADAPTER_OFF, LinkEvent.ADVERTISING_ON, LinkEvent.ADVERTISING_OFF)
        assertEquals(
            listOf(
                LinkEvent.ADAPTER_ON, LinkEvent.ADVERTISING_ON, LinkEvent.ADAPTER_OFF, LinkEvent.ADVERTISING_OFF, LinkEvent.ADAPTER_ON, LinkEvent.ADVERTISING_ON,
            ),
            w.events().filter { it in adapter },
        )
        assertTrue("nobody was there to be cancelled", w.stack.cancelled.isEmpty())
        w.assertQuiet()
    }

    @Test
    fun `a Bluetooth restart whose news was missed is noticed at a wake-up`() {
        w.connected()
        w.stack.power = BleRadio.Power.OFF
        cpu.wakeUp { w.ble.check() }
        cpu.pass(100)
        assertEquals(LinkState.Bluetooth.ADAPTER_OFF, w.states.last())
        w.stack.power = BleRadio.Power.ON
        w.smsArrives(1)
        cpu.pass(1_000)
        assertTrue(w.stack.onAir)
    }

    @Test
    fun `a GATT server that does not open is tried again`() {
        val failures: List<(FakeStack) -> Unit> = listOf({ it.serverFails = 2 }, { it.serverFailsLate = 2 }, { it.serverThrows = true })
        for (fail in failures) {
            val w = SleepWorld()
            w.cpu.pass(1_000)
            w.stack.adapterOff()
            fail(w.stack)
            w.stack.adapterOn()
            w.cpu.pass(500)
            assertEquals(LinkState.Bluetooth.FAILED, w.states.last())
            w.stack.serverThrows = false
            w.cpu.pass(5_000)
            assertTrue(w.stack.onAir)
            assertEquals(LinkState.Bluetooth.READY, w.states.last())
            w.assertQuiet()
        }
    }

    @Test
    fun `no permission, then one`() {
        val w = SleepWorld()
        w.stack.power = BleRadio.Power.NO_PERMISSION
        w.cpu.wakeUp { w.ble.check() }
        w.cpu.pass(1_000)
        assertEquals(LinkState.Bluetooth.NO_PERMISSION, w.states.last())
        w.assertQuiet(onAir = false)
        w.stack.power = BleRadio.Power.ON
        w.cpu.wakeUp { w.ble.check() }
        w.cpu.pass(1_000)
        assertTrue(w.stack.onAir)
    }

    // ------------------------------------------------------------ what can throw

    @Test
    fun `exceptions give everything back`() {
        val iphone = w.connected()
        cpu.pass(3_600_000)
        w.broadcast { error("a bug") }
        w.assertQuiet()
        assertEquals(1, w.broadcastsDone)
        w.store.denied = true
        w.smsArrives(1)
        w.assertQuiet()
        w.store.denied = false
        w.broadcast { end -> end(); end(); error("after its end") }
        assertEquals("once each", 3, w.broadcastsDone)
        cpu.wakeUp { w.hub.onSmsBroadcast { error("the receiver is gone") } }
        w.assertQuiet()
        w.callLog.broken = true
        cpu.wakeUp { w.hub.onCallLogChanged() }
        w.assertQuiet()
        w.stack.respondThrows = true
        iphone.session!!.send { ping = dev.simbridge.protocol.v1.Ping.getDefaultInstance() }
        w.assertQuiet()
        assertEquals(LinkState.Bluetooth.NO_PERMISSION, w.states.last())
        w.stack.respondThrows = false
        assertTrue(w.cpu.acquired > 5)
    }

    @Test
    fun `a forgotten hold ends by itself and is noted`() {
        w.connected()
        w.broadcast { } // never calls end
        cpu.pass(29_000)
        assertTrue(cpu.locked)
        cpu.pass(2_000)
        assertFalse(cpu.locked)
        assertNull(w.events().find { it == LinkEvent.WAKE_LOCK_OVER_LIMIT })
        w.smsArrives(1)
        cpu.pass(6_000)
        assertEquals(1, w.count(LinkEvent.WAKE_LOCK_OVER_LIMIT))
        assertFalse(cpu.locked)
        assertEquals(0, w.holds.open)
    }

    @Test
    fun `TCP waits for a confirmation with the CPU awake, but not for ever`() {
        val key = PocketIphone(w, "none").apply { away = true }.key
        val session = dev.simbridge.link.FakeSession(key = key.publicKey)
        w.store.rows += sms(5)
        cpu.wakeUp { w.onHub { w.hub.onActiveChanged(session.peerStaticKey, session) } }
        cpu.pass(1_000)
        assertEquals(1, session.pushedSms().size)
        w.assertQuiet()
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) = org.junit.Assert.assertArrayEquals(expected, actual)
}
