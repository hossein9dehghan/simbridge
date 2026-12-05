package dev.simbridge.server

import dev.simbridge.server.SilenceReport.Known
import dev.simbridge.server.SilenceReport.Mic
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestResult
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep
import dev.simbridge.shell.Fault
import dev.simbridge.shell.MicNote
import dev.simbridge.shell.Way
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class SilenceReportTest {
    private val full = SilenceReport(
        confirmed = false, ways = mapOf(TestStep.HEADSET to Known.OUTPUT, TestStep.MUTE to Known.HEARD_SILENT), mic = Mic.REACHES, inCall = true, test = TestState.RUNNING, step = TestStep.MUTE,
        leftMs = 12_345, results = TestStep.entries.associateWith { TestResult(TestOutcome.UNCLEAR, -120, -7, 600_000) },
    )

    @Test fun readBackAndSmallEnough() {
        assertEquals(full, SilenceReport.decode(full.encode()))
        assertTrue(full.encode().size in MsgType.SILENCE_STATE_OK.payload)
        assertEquals(SilenceReport(), SilenceReport.decode(SilenceReport().encode()))
    }

    @Test fun wordsThatAreNotKnownAreNotSaid() {
        val text = "confirmed=0\nway_headset=WARP\nmic=LOUD\ntest=SOON\nstep=NEXT\nresult_mute=FINE 1 2 3\nresult_plain=WORKS 9 -400 x\nnew=1"
        assertEquals(SilenceReport(), SilenceReport.decode(text.toByteArray()))
    }

    @Test fun theNamesAreThoseOfTheFinder() {
        for (way in Way.entries) TestStep.valueOf(way.name)
        for (fault in Fault.entries) Known.valueOf(fault.name)
        assertEquals(MicNote.entries.map { it.name }, Mic.entries.map { it.name })
    }

    @Test fun knownAndHopeless() {
        assertTrue(SilenceReport(confirmed = true).isKnown)
        assertFalse(SilenceReport(confirmed = true).isHopeless)
        assertFalse("nothing is known of it", SilenceReport().isHopeless)
        assertTrue(full.isKnown)
        assertFalse(SilenceReport(ways = mapOf(TestStep.HEADSET to Known.REFUSED, TestStep.MUTE to Known.NOT_TRIED)).isHopeless)
        assertTrue(SilenceReport(ways = mapOf(TestStep.HEADSET to Known.NOT_THERE, TestStep.MUTE to Known.NO_VOICE)).isHopeless)
    }

    @Test fun onTheWire() {
        val token = Handshake.randomBytes(32)
        val actions = FakeActions()
        val (a, b) = MemoryLink.pair(1)
        val server = thread { ServerSession(token, actions).run(FrameIo(b)) }
        val client = ClientSession.open(FrameIo(a), token)
        assertTrue(client.canSilenceTest)
        assertEquals(Known.WORKS, client.silenceState().ways[TestStep.MUTE])
        client.silenceWish(SilenceWish.START_TEST)
        client.silenceWish(SilenceWish.LISTENED, TestStep.MUTE, silent = true)
        assertEquals(listOf("START_TEST PLAIN false", "LISTENED MUTE true"), actions.wishes)
        assertEquals("call1 server seconds=5\n", client.soundNumbers())
        client.stop()
        server.join(5_000)
    }

    @Test fun anOlderAppOrServerIsNotAsked() {
        val token = Handshake.randomBytes(32)
        for (type in listOf(MsgType.SILENCE_STATE, MsgType.SILENCE_WISH, MsgType.SOUND_NUMBERS)) {
            val session = ServerSession(token, FakeActions())
            val hello = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 8, ByteArray(32) { 1 }))
            val ok = session.onFrame(hello)
            session.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, hello.payload, 8, ok.payload.copyOfRange(1, 33))))
            val answer = session.onFrame(Frame(type, 1, ByteArray(type.payload.first)))
            assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(answer).code)
        }
    }

    @Test fun nonsenseIsRefusedAndTheSessionGoesOn() {
        val token = Handshake.randomBytes(32)
        val actions = FakeActions()
        val (a, b) = MemoryLink.pair(1)
        val server = thread { ServerSession(token, actions).run(FrameIo(b)) }
        val io = FrameIo(a)
        ClientSession.open(io, token).use { client ->
            io.write(Frame(MsgType.SILENCE_WISH, 99, byteArrayOf(9, 0, 0)))
            assertEquals(ErrorCode.FAILED, RemoteError.of(checkNotNull(io.read(2_000))).code)
            client.ping()
            client.stop()
        }
        server.join(5_000)
        assertThrows(IllegalArgumentException::class.java) { Frame(MsgType.SILENCE_WISH, 1, byteArrayOf(1)) }
    }
}
