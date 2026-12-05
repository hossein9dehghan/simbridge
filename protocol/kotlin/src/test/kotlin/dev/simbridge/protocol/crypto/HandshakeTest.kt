package dev.simbridge.protocol.crypto

import dev.simbridge.protocol.crypto.HandshakeException.Reason
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable

class HandshakeTest {
    private val iStatic = SoftwareKeyAgreement.generate()
    private val rStatic = SoftwareKeyAgreement.generate()
    private val secret = ByteArray(16) { (it * 7).toByte() }

    private fun pairInitiator(pairingSecret: ByteArray = secret, staticKey: StaticKeyAgreement = iStatic) =
        Initiator(staticKey, rStatic.publicKey, HandshakeMode.PAIR, pairingSecret)

    private fun resumeInitiator(staticKey: StaticKeyAgreement = iStatic, responderStatic: ByteArray = rStatic.publicKey) =
        Initiator(staticKey, responderStatic, HandshakeMode.RESUME)

    private fun pairResponder() = Responder(rStatic, FakePairing(secret = secret))

    private fun resumeResponder() = Responder(rStatic, FakePairing(paired = listOf(iStatic.publicKey)))

    private fun handshake(initiator: Initiator, responder: Responder): Pair<Session, Session> {
        val flight = responder.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        val finished = initiator.readServerFinished(flight.serverFinished)
        val rSession = responder.readClientFinished(finished.clientFinished)
        return finished.session to rSession
    }

    private fun assertHandshakeFails(reason: Reason, block: () -> Unit) {
        val e = assertThrows(HandshakeException::class.java, Executable(block))
        assertEquals(reason, e.reason)
    }

    private fun assertSessionsMatch(i: Session, r: Session) {
        assertArrayEquals(i.sessionId, r.sessionId)
        assertEquals(16, i.sessionId.size)
        assertArrayEquals(rStatic.publicKey, i.peerStaticKey)
        assertArrayEquals(iStatic.publicKey, r.peerStaticKey)
        for (channel in Channel.entries) {
            repeat(3) { n ->
                val up = "i2r ${channel.name} $n".toByteArray()
                assertArrayEquals(up, r.opener(channel).open(i.sealer(channel).seal(up)))
                val down = "r2i ${channel.name} $n".toByteArray()
                assertArrayEquals(down, i.opener(channel).open(r.sealer(channel).seal(down)))
            }
        }
    }

    // ------------------------------------------------------------------ success

    @Test
    fun `pair mode handshake`() {
        val responder = pairResponder()
        val (i, r) = handshake(pairInitiator(), responder)
        assertEquals(HandshakeMode.PAIR, i.mode)
        assertEquals(HandshakeMode.PAIR, r.mode)
        assertEquals(HandshakeMode.PAIR, responder.mode)
        assertSessionsMatch(i, r)
    }

    @Test
    fun `resume mode handshake`() {
        val (i, r) = handshake(resumeInitiator(), resumeResponder())
        assertEquals(HandshakeMode.RESUME, i.mode)
        assertEquals(HandshakeMode.RESUME, r.mode)
        assertSessionsMatch(i, r)
    }

    @Test
    fun `message sizes and every connection gets fresh keys`() {
        val initiator = resumeInitiator()
        val responder = resumeResponder()
        val clientHello = initiator.clientHello()
        val flight = responder.readClientHello(clientHello)
        assertEquals(165, clientHello.size)
        assertEquals(99, flight.serverHello.size)
        assertEquals(33, flight.serverFinished.size)
        initiator.readServerHello(flight.serverHello)
        val finished = initiator.readServerFinished(flight.serverFinished)
        assertEquals(33, finished.clientFinished.size)

        val (again, _) = handshake(resumeInitiator(), resumeResponder())
        assertFalse(finished.session.sessionId.contentEquals(again.sessionId))
    }

    // ------------------------------------------------------------------ authentication failures

    @Test
    fun `wrong pairing secret is rejected`() {
        val initiator = pairInitiator(pairingSecret = secret.flip(0))
        val responder = pairResponder()
        val flight = responder.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { initiator.readServerFinished(flight.serverFinished) }
        // An initiator that ignores the failure still cannot produce a valid ClientFinished.
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { responder.readClientFinished(byteArrayOf(0x04) + ByteArray(32)) }
        assertEquals(HandshakeMode.PAIR, responder.mode)
    }

    @Test
    fun `tampered ServerFinished is rejected`() {
        val initiator = resumeInitiator()
        val flight = resumeResponder().readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { initiator.readServerFinished(flight.serverFinished.flip(32)) }
    }

    @Test
    fun `tampered ClientFinished is rejected`() {
        val initiator = pairInitiator()
        val responder = pairResponder()
        val flight = responder.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        val clientFinished = initiator.readServerFinished(flight.serverFinished).clientFinished
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { responder.readClientFinished(clientFinished.flip(1)) }
        // The responder is now dead, even for the genuine message.
        assertThrows(IllegalStateException::class.java) { responder.readClientFinished(clientFinished) }
    }

    @Test
    fun `tampered hello messages break the transcript`() {
        // ClientHello nonce modified in transit.
        val i1 = resumeInitiator()
        val f1 = resumeResponder().readClientHello(i1.clientHello().flip(164))
        i1.readServerHello(f1.serverHello)
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { i1.readServerFinished(f1.serverFinished) }

        // ServerHello nonce modified in transit.
        val i2 = resumeInitiator()
        val f2 = resumeResponder().readClientHello(i2.clientHello())
        i2.readServerHello(f2.serverHello.flip(98))
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { i2.readServerFinished(f2.serverFinished) }
    }

    @Test
    fun `responder without s_R cannot impersonate`() {
        val impostor = Responder(SoftwareKeyAgreement.generate(), FakePairing(paired = listOf(iStatic.publicKey)))
        val initiator = resumeInitiator()
        val flight = impostor.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { initiator.readServerFinished(flight.serverFinished) }
    }

    @Test
    fun `initiator claiming a paired S_I without s_I is rejected`() {
        val attackerKey = SoftwareKeyAgreement.generate()
        val liar = object : StaticKeyAgreement {
            override val publicKey = iStatic.publicKey
            override fun agree(peerPublic: ByteArray) = attackerKey.agree(peerPublic)
        }
        val initiator = resumeInitiator(staticKey = liar)
        val responder = resumeResponder()
        val flight = responder.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { initiator.readServerFinished(flight.serverFinished) }
        assertHandshakeFails(Reason.BAD_FINISHED_MAC) { responder.readClientFinished(byteArrayOf(0x04) + ByteArray(32)) }
    }

    // ------------------------------------------------------------------ ClientHello policy

    @Test
    fun `unknown S_I in resume mode is rejected before replying`() {
        val stranger = SoftwareKeyAgreement.generate()
        assertHandshakeFails(Reason.UNKNOWN_INITIATOR) {
            resumeResponder().readClientHello(resumeInitiator(staticKey = stranger).clientHello())
        }
    }

    @Test
    fun `pair mode without an open pairing secret is rejected`() {
        val responder = Responder(rStatic, FakePairing(paired = listOf(iStatic.publicKey), secret = null))
        assertHandshakeFails(Reason.PAIRING_NOT_OPEN) { responder.readClientHello(pairInitiator().clientHello()) }
    }

    @Test
    fun `bad version and mode are rejected`() {
        val hello = resumeInitiator().clientHello()
        assertHandshakeFails(Reason.UNSUPPORTED_VERSION) { resumeResponder().readClientHello(hello.copyOf().also { it[1] = 2 }) }
        for (mode in listOf<Byte>(0, 3, -1)) {
            assertHandshakeFails(Reason.UNSUPPORTED_MODE) { resumeResponder().readClientHello(hello.copyOf().also { it[2] = mode }) }
        }

        val initiator = resumeInitiator()
        val flight = resumeResponder().readClientHello(initiator.clientHello())
        assertHandshakeFails(Reason.UNSUPPORTED_VERSION) { initiator.readServerHello(flight.serverHello.copyOf().also { it[1] = 2 }) }
    }

    @Test
    fun `malformed messages are rejected`() {
        val hello = resumeInitiator().clientHello()
        for (bad in listOf(ByteArray(0), hello.copyOf(164), hello + 0.toByte(), hello.copyOf().also { it[0] = 0x02 })) {
            assertHandshakeFails(Reason.MALFORMED_MESSAGE) { resumeResponder().readClientHello(bad) }
        }

        val initiator = resumeInitiator()
        val flight = resumeResponder().readClientHello(initiator.clientHello())
        assertHandshakeFails(Reason.MALFORMED_MESSAGE) { initiator.readServerHello(flight.serverHello.copyOf(98)) }

        val i2 = resumeInitiator()
        val f2 = resumeResponder().readClientHello(i2.clientHello())
        i2.readServerHello(f2.serverHello)
        assertHandshakeFails(Reason.MALFORMED_MESSAGE) { i2.readServerFinished(f2.serverFinished.copyOf().also { it[0] = 0x04 }) }
    }

    @Test
    fun `invalid curve points are rejected`() {
        val hello = resumeInitiator().clientHello()
        assertHandshakeFails(Reason.INVALID_PUBLIC_KEY) { resumeResponder().readClientHello(hello.flip(67)) } // E_I.y
        assertHandshakeFails(Reason.INVALID_PUBLIC_KEY) { resumeResponder().readClientHello(hello.flip(132)) } // S_I.y

        val initiator = resumeInitiator()
        val flight = resumeResponder().readClientHello(initiator.clientHello())
        assertHandshakeFails(Reason.INVALID_PUBLIC_KEY) { initiator.readServerHello(flight.serverHello.flip(66)) } // E_R.y
    }

    // ------------------------------------------------------------------ API misuse

    @Test
    fun `calls out of order are rejected`() {
        val initiator = resumeInitiator()
        assertThrows(IllegalStateException::class.java) { initiator.readServerFinished(ByteArray(33)) }
        initiator.clientHello()
        assertThrows(IllegalStateException::class.java) { initiator.clientHello() }

        val responder = resumeResponder()
        assertThrows(IllegalStateException::class.java) { responder.readClientFinished(ByteArray(33)) }

        assertThrows(IllegalArgumentException::class.java) { Initiator(iStatic, rStatic.publicKey, HandshakeMode.PAIR) }
        assertThrows(IllegalArgumentException::class.java) { Initiator(iStatic, rStatic.publicKey, HandshakeMode.PAIR, ByteArray(15)) }
        assertThrows(IllegalArgumentException::class.java) { Initiator(iStatic, rStatic.publicKey, HandshakeMode.RESUME, secret) }
        assertThrows(IllegalArgumentException::class.java) { Initiator(iStatic, ByteArray(65), HandshakeMode.RESUME) }
    }
}
