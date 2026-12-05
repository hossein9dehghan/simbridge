package dev.simbridge.adb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * Independent: the real adb (AOSP code with BoringSSL) talks to our protocol code over loopback.
 *
 * Opt-in with `./gradlew :app:testDebugUnitTest -PadbInterop`, because it starts a private adb
 * server (own port, own HOME, so never ~/.android). Run it only with no phone attached by USB:
 * any adb server scans USB.
 */
class AdbInteropTest {
    @get:Rule val tmp = TemporaryFolder()
    private val serverPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    @Before fun setUp() {
        assumeTrue("pass -PadbInterop to run", System.getProperty("simbridge.adbInterop") == "true")
        assumeTrue("no adb binary", adbBinary() != null)
        TestTls.install()
    }

    @After fun killPrivateServer() {
        if (System.getProperty("simbridge.adbInterop") == "true") adb("kill-server")
    }

    private fun adb(vararg args: String): String {
        val log = File.createTempFile("adb", ".log", tmp.root)
        val process = ProcessBuilder(listOf(adbBinary()!!.path, "-P", "$serverPort") + args)
            .redirectErrorStream(true)
            .redirectOutput(log) // not a pipe: the daemonized server would keep it open
            .apply {
                environment().keys.removeAll { it.startsWith("ADB_") || it.startsWith("ANDROID_") }
                environment()["HOME"] = tmp.root.path
                environment()["LOGNAME"] = "throwaway" // ends up in the public key's comment
                environment()["HOSTNAME"] = "test"
                environment()["TMPDIR"] = tmp.root.path
                environment()["ADB_MDNS_AUTO_CONNECT"] = "0"
                environment()["ADB_MDNS_OPENSCREEN"] = "0"
            }
            .start()
        check(process.waitFor(60, TimeUnit.SECONDS)) { process.destroyForcibly(); "adb ${args[0]} hangs" }
        return log.readText()
    }

    private fun throwawayPublicKey() = tmp.root.resolve(".android/adbkey.pub").readText().trim()

    @Test fun realAdbPairsWithOurServer() {
        val server = FakePairingServer("123456", guid = "adb-FAKE-abcdef")
        val output = server.use { adb("pair", "127.0.0.1:${it.port}", "123456") }
        assertTrue(output, output.contains("Successfully paired to 127.0.0.1:${server.port} [guid=adb-FAKE-abcdef]"))
        val received = server.received.get(5, TimeUnit.SECONDS)
        assertEquals(throwawayPublicKey(), received.publicKey)
        writeTranscript(received)
    }

    @Test fun realAdbWithAWrongCodeFails() {
        val server = FakePairingServer("123456")
        val output = server.use { adb("pair", "127.0.0.1:${it.port}", "123457") }
        assertFalse(output, output.contains("Successfully"))
        // adb 37.0.3's server dies after this failure ("protocol fault"), so look at its log.
        val log = tmp.root.walk().filter { it.name.startsWith("adb.") && it.extension == "log" }.joinToString { it.readText() }
        assertTrue(log, log.contains("Handshake succeeded") && log.contains("pairing_connection") && log.contains("Failed to decrypt"))
        assertNull(server.received.get(5, TimeUnit.SECONDS).peerInfo) // got its PeerInfo, could not open it
    }

    /** Shows that FakeAdbd, the other side in AdbConnectionTest, is what a real adb expects. */
    @Test fun realAdbConnectsToFakeAdbd() {
        adb("start-server")
        val expectedKey = throwawayPublicKey().substringBefore(' ')
        var command = ""
        FakeAdbd(
            accepts = {
                val rsa = java.security.KeyFactory.getInstance("RSA").translateKey(it) as java.security.interfaces.RSAPublicKey
                java.util.Base64.getEncoder().encodeToString(encodeAndroidPubkey(rsa)) == expectedKey
            },
            shell = { command = it; listOf("from ".toByteArray(), "fake adbd\n".toByteArray()) },
        ).use { adbd ->
            val address = "127.0.0.1:${adbd.port}"
            val connected = adb("connect", address)
            assertTrue(connected, connected.contains("connected to $address"))
            assertEquals("from fake adbd\n", adb("-s", address, "shell", "echo", "hi").replace("\r", ""))
            assertEquals("echo hi", command)
        }
    }

    /** With -PadbTranscript=<file>: keeps this pairing for Spake2Test.recordedPairingWithRealAdb. */
    private fun writeTranscript(r: FakePairingServer.Received) {
        val file = System.getProperty("simbridge.adbTranscript")?.let(::File) ?: return
        file.writeText(
            """
            # One pairing between `adb pair` (${adb("version").lines()[1].trim()}, BoringSSL, SPAKE2 alice)
            # and FakePairingServer (bob), written by AdbInteropTest. All keys in it are throwaway.
            password ${r.password.toHex()}
            bob_random ${r.bobRandom.toHex()}
            bob_msg ${r.bobMsg.toHex()}
            alice_msg ${r.aliceMsg.toHex()}
            alice_public_key ${r.publicKey!!.toByteArray().toHex()}
            alice_peer_info ${r.alicePeerInfo.toHex()}

            """.trimIndent(),
        )
    }
}
