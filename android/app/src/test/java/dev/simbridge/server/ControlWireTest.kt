package dev.simbridge.server

import dev.simbridge.controls.ControlCenter
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class ControlWireTest {
    private val token = Handshake.randomBytes(32)

    @Test fun reportsTravelWhole() {
        val report = ControlReport(setOf(Control.AIRPLANE_MODE, Control.WIFI), mapOf(Control.WIFI to Reason.UNDONE, Control.RESTART to Reason.IN_A_CALL), mapOf(Control.AIRPLANE_MODE to 60))
        assertEquals(report, ControlReport.decode(report.encode()))
        assertEquals(ControlReport(), ControlReport.decode(ControlReport().encode()))
        val all = ControlReport(ControlCenter.ALL.toSet(), ControlCenter.ALL.associateWith { Reason.NEEDS_USB_DEBUGGING }, ControlCenter.ALL.associateWith { 60 })
        assertTrue("${all.encode().size}", all.encode().size in MsgType.CONTROL_STATE_OK.payload)
    }

    @Test fun whatANewerServerSaysAndWhatNobodySays() {
        fun decode(text: String) = ControlReport.decode(text.toByteArray())
        assertEquals(ControlReport(setOf(Control.WIFI)), decode("teleport=1 - 0\nwifi=1 - 0 more"))
        assertEquals(Reason.FAILED, decode("wifi=0 SOMETHING_NEW 0").failed[Control.WIFI])
        for (bad in listOf("wifi=1", "wifi=1 -", "wifi=1 - x")) assertThrows(bad, WireException::class.java) { decode(bad) }
    }

    @Test fun wishes() {
        assertEquals(Control.DATA_SIM to 7, ControlReport.decodeWish(ControlReport.wish(Control.DATA_SIM, 7)))
        assertTrue(ControlReport.wish(Control.REFRESH_NETWORK, Int.MIN_VALUE).size in MsgType.CONTROL_SET.payload)
        for (bad in listOf("control=teleport\nvalue=1", "control=control_unspecified\nvalue=1", "control=unrecognized\nvalue=1", "control=wifi", "control=wifi\nvalue=x")) {
            assertNull(bad, ControlReport.decodeWish(bad.toByteArray()))
        }
    }

    @Test fun bothSidesTogether() {
        val (a, b) = MemoryLink.pair(1)
        val actions = FakeActions()
        thread { ServerSession(token, actions).run(FrameIo(b)) }
        val client = ClientSession.open(FrameIo(a), token)
        assertTrue(client.canControl)
        assertEquals(ControlReport(), client.controlState())
        assertEquals(setOf(Control.LOCATION), client.controlSet(Control.LOCATION, 0).working)
        assertEquals(setOf(Control.LOCATION), client.controlSeen().working)
        client.ping()
        client.close()
    }

    @Test fun anOlderAppCannotAskAndAnUnknownWishKeepsTheSession() {
        fun session(version: Int): ServerSession {
            val session = ServerSession(token, FakeActions())
            val hello = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, version, ByteArray(32)))
            val ok = session.onFrame(hello)
            session.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, hello.payload, ok.payload[0].toInt(), ok.payload.copyOfRange(1, 33))))
            return session
        }
        val set = Frame(MsgType.CONTROL_SET, 1, "control=teleport\nvalue=1".toByteArray())
        assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(session(7).onFrame(Frame(MsgType.CONTROL_STATE, 1))).code)
        val new = session(8)
        assertEquals(ErrorCode.FAILED, RemoteError.of(new.onFrame(set)).code)
        assertEquals(ServerSession.State.READY, new.state)
    }

    @Test fun messagesAreAllowedAndTakenBack() {
        val (a, b) = MemoryLink.pair(1)
        val actions = FakeActions()
        thread { ServerSession(token, actions).run(FrameIo(b)) }
        val client = ClientSession.open(FrameIo(a), token)
        assertTrue(client.canAllowMessages)
        assertTrue(client.allowMessages(true))
        assertFalse(client.allowMessages(false))
        actions.grantFails = true
        assertThrows(RemoteError::class.java) { client.allowMessages(true) }
        client.ping() // a refusal keeps the session
        assertEquals(listOf("messages true", "messages false", "messages true"), actions.calls)
        client.close()
    }

    @Test fun anOlderAppCannotAskForMessages() {
        fun answer(version: Int, wish: Int): Frame {
            val session = ServerSession(token, FakeActions())
            val hello = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, version, ByteArray(32)))
            val ok = session.onFrame(hello)
            session.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, hello.payload, ok.payload[0].toInt(), ok.payload.copyOfRange(1, 33))))
            return session.onFrame(Frame(MsgType.ALLOW_MESSAGES, 1, byteArrayOf(wish.toByte())))
        }
        assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(answer(8, 1)).code)
        assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(answer(9, 2)).code)
        assertEquals(MsgType.ALLOW_MESSAGES_OK, answer(9, 1).type)
    }

    // ------------------------------------------------------------ commands

    @Test fun commandsAreConstantsAndNumbers() {
        val word = Regex("[A-Za-z0-9/_.-]+")
        for (control in ControlCenter.ALL) for (value in listOf(-1, 0, 1, 2, 3, 99)) for (command in ControlCommands.of(control, value)) {
            assertTrue(command.toString(), command.all(word::matches))
            assertTrue(command.first().startsWith("/system/bin/"))
        }
        assertEquals(listOf("/system/bin/cmd", "connectivity", "airplane-mode", "enable"), ControlCommands.of(Control.AIRPLANE_MODE, 1).first())
        assertEquals(listOf("/system/bin/svc", "data", "disable"), ControlCommands.of(Control.MOBILE_DATA, 0).last())
    }

    @Test fun theScreenIsNeverSwitchedOnAndNothingIsSwitchedOffForGood() {
        for (value in 0..1) assertEquals("ShellScreen does it", emptyList<List<String>>(), ControlCommands.of(Control.SCREEN, value))
        val all = ControlCenter.ALL.flatMap { c -> (0..3).flatMap { ControlCommands.of(c, it) } }.map { it.joinToString(" ") }
        for (never in listOf("shutdown", "-p", "wakeup", "install", "dismiss", "locksettings", "224")) assertFalse(never, all.any { never in it.split(' ') })
    }

    @Test fun bluetoothAsDumpsysSaysIt() {
        assertEquals(true, ControlCommands.bluetoothOn("Bluetooth Status\n  enabled: true\n  state: ON\n  address: XX:XX\n"))
        assertEquals(false, ControlCommands.bluetoothOn("Bluetooth Status\n  enabled: false\n  state: BLE_ON\n"))
        assertEquals(false, ControlCommands.bluetoothOn("  state: TURNING_OFF\n"))
        assertEquals(true, ControlCommands.bluetoothOn("  enabled: true\n"))
        assertNull(ControlCommands.bluetoothOn("Can't find service"))
    }

    // ------------------------------------------------------------ the file

    @Test fun recordsAreReadBackAndHalfOfOneIsNot() {
        val record = ControlRecord(
            mapOf(AirSetting.RADIOS to ControlRecord.Was("cell,bluetooth,wifi", "cell"), AirSetting.APM to ControlRecord.Was(null, "1"), AirSetting.APM_WIFI to ControlRecord.Was("", "1")),
            ControlRecord.Air(null, bluetooth = true, wifi = false, refresh = false), ControlRecord.Wifi(77),
        )
        val text = record.encode("boot-1")
        assertEquals(record to "boot-1", ControlRecord.decode(text))
        assertNull(ControlRecord.decode(""))
        assertNull(ControlRecord.decode("something else\n"))
        for (cut in 0 until text.length) ControlRecord.decode(text.take(cut)) // never throws
        assertNull("a line that was cut off", ControlRecord.decode(text.dropLast(1))!!.first.wifi)
        assertTrue(ControlRecord().isEmpty)
    }

    @Test fun radios() {
        assertEquals("cell,uwb,wimax", AirSetting.narrowed("cell,bluetooth,uwb,wifi,wimax"))
        assertEquals("cell", AirSetting.narrowed("bluetooth,wifi"))
        assertEquals("not set: only the mobile network", "cell", AirSetting.narrowed(null))
        assertEquals(1, AirSetting.wanted("cell", 32).size)
        assertEquals(AirSetting.entries.size, AirSetting.wanted("cell", 33).size)
    }
}
