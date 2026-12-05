package dev.simbridge.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class SessionTest {
    private val token = Handshake.randomBytes(32)
    private val actions = FakeActions()
    private val clock = FakeClock()

    private fun session(t: ByteArray = token) = ServerSession(t, actions, nowMs = clock.read)

    private fun hello(min: Int = 1, max: Int = 1) = Frame(MsgType.HELLO, 0, Handshake.helloPayload(min, max, ByteArray(32) { 1 }))

    private fun proofFor(hello: Frame, ok: Frame, t: ByteArray = token) =
        Frame(MsgType.PROOF, 0, Handshake.appProof(t, hello.payload, ok.payload[0].toInt(), ok.payload.copyOfRange(1, 33)))

    private fun ready(): ServerSession = session().also {
        val h = hello()
        assertEquals(MsgType.READY, it.onFrame(proofFor(h, it.onFrame(h))).type)
    }

    private fun refused(s: ServerSession, f: Frame, code: ErrorCode) {
        assertEquals(code, RemoteError.of(s.onFrame(f)).code)
        assertEquals(ServerSession.State.CLOSED, s.state)
        assertThrows(IllegalStateException::class.java) { s.onFrame(Frame(MsgType.PING, 1)) }
    }

    // --- State machine ---

    @Test fun handshakeThenRequests() {
        val s = ready()
        assertArrayEquals(byteArrayOf(5), s.onFrame(Frame(MsgType.PING, 9, byteArrayOf(5))).payload)
        val status = s.onFrame(Frame(MsgType.STATUS, 10))
        assertEquals(10, status.id)
        assertEquals("2000", Fields.decode(status.payload)["uid"])
        assertEquals(MsgType.VERSION_OK, s.onFrame(Frame(MsgType.VERSION, 11)).type)
        assertEquals(listOf("status", "version"), actions.calls)
    }

    @Test fun nothingWorksBeforeTheProof() {
        for (type in MsgType.entries) {
            val f = Frame(type, 1, ByteArray(type.payload.first))
            if (type != MsgType.HELLO) refused(session(), f, ErrorCode.UNEXPECTED_MESSAGE)
            if (type != MsgType.PROOF) refused(session().also { it.onFrame(hello()) }, f, ErrorCode.UNEXPECTED_MESSAGE)
        }
        assertTrue(actions.calls.isEmpty())
    }

    @Test fun wrongProofs() {
        val h = hello()
        refused(session().also { it.onFrame(h) }, Frame(MsgType.PROOF, 0, ByteArray(32)), ErrorCode.AUTH_FAILED)
        // Another token
        session().let { refused(it, proofFor(h, it.onFrame(h), Handshake.randomBytes(32)), ErrorCode.AUTH_FAILED) }
        // The server's own proof reflected
        session().let { refused(it, Frame(MsgType.PROOF, 0, it.onFrame(h).payload.copyOfRange(33, 65)), ErrorCode.AUTH_FAILED) }
        // A proof replayed from another session: the server's nonce differs
        val old = session()
        val replay = proofFor(h, old.onFrame(h))
        session().let { it.onFrame(h); refused(it, replay, ErrorCode.AUTH_FAILED) }
        assertTrue(actions.calls.isEmpty())
    }

    @Test fun versionMismatch() {
        refused(session(), hello(10, 10), ErrorCode.UNSUPPORTED_VERSION)
        refused(session(), hello(0, 1), ErrorCode.UNSUPPORTED_VERSION)
        assertEquals(9, session().onFrame(hello(1, 10)).payload[0].toInt())
        assertEquals("an older app", 1, session().onFrame(hello(1, 1)).payload[0].toInt())
    }

    @Test fun readyRefusesAnswersAndASecondHandshake() {
        val requests = setOf(MsgType.PING, MsgType.STATUS, MsgType.VERSION, MsgType.GRANT_SECURE_SETTINGS, MsgType.GRANT_CALL_CONTROL, MsgType.STOP,
            MsgType.AUDIO_START, MsgType.AUDIO_IO, MsgType.AUDIO_STOP, MsgType.AUDIO_PREPARE, MsgType.SHARE_STATE, MsgType.SHARE_ON, MsgType.SHARE_OFF, MsgType.RENEW_OPEN, MsgType.RENEW_CLOSE,
            MsgType.AUDIO_TAKE, MsgType.AUDIO_CALL, MsgType.SCREEN_OFF, MsgType.CONTROL_STATE, MsgType.CONTROL_SET, MsgType.CONTROL_SEEN, MsgType.SILENCE_STATE, MsgType.SILENCE_WISH, MsgType.SOUND_NUMBERS, MsgType.ALLOW_MESSAGES,
            MsgType.BLUETOOTH_SHARE, MsgType.NETWORK_MODES)
        for (type in MsgType.entries - requests) refused(ready(), Frame(type, 1, ByteArray(type.payload.first)), ErrorCode.UNEXPECTED_MESSAGE)
    }

    @Test fun rateLimit() {
        val s = ready()
        repeat(Wire.MAX_REQUESTS_PER_SECOND) { assertEquals(MsgType.PONG, s.onFrame(Frame(MsgType.PING, it)).type) }
        clock.now += 1_000
        repeat(Wire.MAX_REQUESTS_PER_SECOND) { assertEquals(MsgType.PONG, s.onFrame(Frame(MsgType.PING, it)).type) }
        refused(s, Frame(MsgType.PING, 99), ErrorCode.TOO_MANY_REQUESTS)
    }

    @Test fun grantIsOnlyDoneOnRequestAndAFailureKeepsTheSession() {
        val s = ready()
        actions.grantFails = true
        val e = RemoteError.of(s.onFrame(Frame(MsgType.GRANT_SECURE_SETTINGS, 1)))
        assertEquals(ErrorCode.FAILED, e.code)
        actions.grantFails = false
        assertEquals(MsgType.GRANT_OK, s.onFrame(Frame(MsgType.GRANT_SECURE_SETTINGS, 2)).type)
        assertEquals(MsgType.PONG, s.onFrame(Frame(MsgType.PING, 3)).type)
    }

    @Test fun callControlIsItsOwnRequestWithoutParameters() {
        val s = ready()
        actions.grantFails = true
        assertEquals(ErrorCode.FAILED, RemoteError.of(s.onFrame(Frame(MsgType.GRANT_CALL_CONTROL, 1))).code)
        actions.grantFails = false
        assertEquals(MsgType.GRANT_OK, s.onFrame(Frame(MsgType.GRANT_CALL_CONTROL, 2)).type)
        assertEquals(listOf("call control", "call control"), actions.calls)
        assertThrows(IllegalArgumentException::class.java) { Frame(MsgType.GRANT_CALL_CONTROL, 3, byteArrayOf(1)) }
        refused(session(), Frame(MsgType.GRANT_CALL_CONTROL, 1), ErrorCode.UNEXPECTED_MESSAGE)
    }

    @Test fun theDisplayGoesOffInProtocol7Only() {
        val h = hello(1, 7)
        val s = session()
        s.onFrame(proofFor(h, s.onFrame(h)))
        assertEquals(MsgType.SCREEN_OFF_OK, s.onFrame(Frame(MsgType.SCREEN_OFF, 1)).type)
        actions.screenFails = true
        assertEquals(ErrorCode.FAILED, RemoteError.of(s.onFrame(Frame(MsgType.SCREEN_OFF, 2))).code)
        assertEquals(MsgType.PONG, s.onFrame(Frame(MsgType.PING, 3)).type)
        assertEquals(listOf("screen off", "screen off"), actions.calls)
        refused(ready(), Frame(MsgType.SCREEN_OFF, 1), ErrorCode.BAD_FRAME)
        assertEquals(2, actions.calls.size)
    }

    @Test fun tokensHaveAFixedSize() {
        assertThrows(IllegalArgumentException::class.java) { session(ByteArray(0)).onFrame(hello()) }
    }

    // --- Both sides together ---

    private class Running(val client: FrameIo, val end: AtomicReference<ServerSession.End>, val thread: Thread) {
        fun end(): ServerSession.End {
            thread.join(5_000)
            assertFalse("server still running", thread.isAlive)
            return end.get()
        }
    }

    private fun serve(t: ByteArray = token, chunk: Int = 1): Running {
        val (a, b) = MemoryLink.pair(chunk)
        val end = AtomicReference<ServerSession.End>()
        val th = thread { end.set(ServerSession(t, actions).run(FrameIo(b))) }
        return Running(FrameIo(a), end, th)
    }

    @Test fun wholeSession() {
        val r = serve()
        val c = ClientSession.open(r.client, token)
        assertEquals(9, c.protocol)
        repeat(3) { c.ping() }
        assertEquals("2000", c.status()["uid"])
        assertEquals("1", c.version()["protocol_max"])
        c.grantSecureSettings()
        c.stop()
        assertEquals(ServerSession.End.STOPPED, r.end())
        assertEquals(listOf("status", "version", "grant", "stop"), actions.calls)
    }

    @Test fun clientRefusesAServerWithoutTheToken() {
        val r = serve(t = Handshake.randomBytes(32))
        val e = assertThrows(WireException::class.java) { ClientSession.open(r.client, token) }
        assertEquals(ErrorCode.AUTH_FAILED, e.code)
        assertEquals("our proof was never sent", ServerSession.End.PEER_CLOSED, r.end())
    }

    @Test fun peerClosingEndsTheSessionWithoutStoppingTheServer() {
        val r = serve()
        ClientSession.open(r.client, token).close()
        assertEquals(ServerSession.End.PEER_CLOSED, r.end())
        assertFalse("stop" in actions.calls)
    }

    @Test fun garbageIsAnsweredAndClosed() {
        val (a, b) = MemoryLink.pair()
        val end = AtomicReference<ServerSession.End>()
        val th = thread { end.set(ServerSession(token, actions).run(FrameIo(b))) }
        a.write("GET / HTTP/1.1\r\n\r\n".toByteArray(), 1000)
        assertEquals(MsgType.ERROR, FrameIo(a).read(2_000)!!.type)
        th.join(5_000)
        assertEquals(ServerSession.End.REFUSED, end.get())
    }

    /** The handshake has one deadline, so a peer cannot stretch it frame by frame. */
    @Test fun silentPeerTimesOut() {
        val silent = object : ByteLink {
            override fun read(buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int {
                assertTrue(timeoutMs <= Wire.HANDSHAKE_TIMEOUT_MS)
                throw SocketTimeoutException("test")
            }
            override fun write(bytes: ByteArray, timeoutMs: Long) = Unit
            override fun close() = Unit
        }
        assertEquals(ServerSession.End.TIMEOUT, session().run(FrameIo(silent)))
    }

    @Test fun clientRefusesWrongAnswers() {
        fun answerWith(make: (Frame) -> Frame): Throwable {
            val (a, b) = MemoryLink.pair()
            thread { runCatching { FrameIo(b).let { it.write(make(it.read(5_000)!!)) } } }
            return assertThrows(IOException::class.java) { ClientSession.open(FrameIo(a), token) }
        }
        assertTrue(answerWith { Frame(MsgType.READY, 0) } is WireException)
        assertTrue(answerWith { Frame(MsgType.HELLO_OK, 5, ByteArray(65)) } is WireException) // other request id
        assertTrue(answerWith { Frame(MsgType.HELLO_OK, 0, ByteArray(65)) } is WireException) // version 0
        assertTrue(answerWith { Frame.error(0, ErrorCode.UNSUPPORTED_VERSION, "server speaks 2..2") } is RemoteError)
    }
}
