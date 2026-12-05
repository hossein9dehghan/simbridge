package dev.simbridge.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.net.ConnectException
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/** Our client against our server: self-consistency, plus error handling. With both ways to TLS; the server's is BoringSSL, as adbd's. */
@RunWith(Parameterized::class)
class PairingClientTest(private val tls: PairingTls.Opener) {
    private val logs = StringBuilder()
    private fun client(key: AdbKey = KEY) = PairingClient(key, tls) { logs.appendLine(it) }

    private fun pairWith(server: FakePairingServer, code: String = CODE) =
        server.use { client().pair("127.0.0.1", it.port, code, "SimBridge@test") }

    @Test fun pairsAndDeliversOurPublicKey() {
        val server = FakePairingServer(CODE, guid = "adb-SERIAL-abc")
        assertEquals("adb-SERIAL-abc", pairWith(server))
        val received = server.received.get(5, TimeUnit.SECONDS)
        assertEquals(PairingClient.PEER_INFO_SIZE, received.peerInfo!!.size)
        assertEquals(KEY.adbPublicKey("SimBridge@test"), received.publicKey)
    }

    @Test fun logsHoldNoSecrets() {
        pairWith(FakePairingServer(CODE, guid = "adb-SERIAL-abc"))
        assertTrue(logs.contains("TLSv1.3"))
        assertFalse(logs.contains(CODE))
        assertFalse(logs.contains("SERIAL"))
        assertFalse(logs.contains(KEY.adbPublicKey("x").take(40)))
    }

    @Test fun wrongCode() {
        val server = FakePairingServer("654321")
        val e = assertThrows(PairingClient.WrongCodeException::class.java) { pairWith(server) }
        assertFalse(e.message!!.contains(CODE))
        assertNull(server.received.get(5, TimeUnit.SECONDS).peerInfo) // got our PeerInfo, could not open it
    }

    @Test fun connectionClosedInsteadOfPeerInfoCountsAsWrongCode() {
        assertThrows(PairingClient.WrongCodeException::class.java) {
            pairWith(FakePairingServer(CODE, misbehave = FakePairingServer.Misbehave.CLOSE_AFTER_SPAKE2))
        }
    }

    /** A man in the middle has a different TLS session on each side, hence different exported bytes. */
    @Test fun otherTlsSessionFails() {
        assertThrows(PairingClient.WrongCodeException::class.java) {
            pairWith(FakePairingServer(CODE, misbehave = FakePairingServer.Misbehave.SWITCH_TLS_SESSION))
        }
    }

    @Test fun malformedPacketsAreNotReportedAsAWrongCode() {
        for (kind in listOf(
            FakePairingServer.Misbehave.GARBAGE_SPAKE2_MSG,
            FakePairingServer.Misbehave.WRONG_VERSION,
            FakePairingServer.Misbehave.HUGE_PACKET,
        )) {
            val e = assertThrows("$kind", PairingClient.PairingException::class.java) { pairWith(FakePairingServer(CODE, misbehave = kind)) }
            assertFalse("$kind", e is PairingClient.WrongCodeException)
        }
    }

    @Test fun refusesAnythingButSixDigitsAndDoesNotEchoIt() {
        val e = assertThrows(IllegalArgumentException::class.java) { client().pair("127.0.0.1", 1, "12345x", "n") }
        assertFalse(e.message!!.contains("12345"))
    }

    @Test fun closedPortIsAConnectException() {
        val port = ServerSocket(0).use { it.localPort }
        assertThrows(ConnectException::class.java) { client().pair("127.0.0.1", port, CODE, "n") }
    }

    companion object {
        private const val CODE = "012345"
        private lateinit var KEY: AdbKey

        @Parameterized.Parameters @JvmStatic fun ways() = listOf(TestTls.platform, TestTls.small)

        @BeforeClass @JvmStatic fun setUp() {
            TestTls.install()
            KEY = AdbKey.generate()
        }
    }
}
