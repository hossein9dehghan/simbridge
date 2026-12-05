package dev.simbridge.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Against FakeAdbd, which AdbInteropTest shows to be acceptable to the real adb client. */
class AdbConnectionTest {
    private fun connect(adbd: FakeAdbd, key: AdbKey = KEY) = AdbConnection.connect("127.0.0.1", adbd.port, key) {}

    private fun adbd(shell: (String) -> List<ByteArray>?) =
        FakeAdbd({ it.encoded.contentEquals(KEY.publicKey.encoded) }, shell)

    @Test fun runsAShellCommand() {
        var seen = ""
        adbd { seen = it; listOf("hello ".toByteArray(), "world\n".toByteArray()) }.use { adbd ->
            connect(adbd).use { adb ->
                assertTrue(adb.banner.startsWith("device::"))
                assertEquals("hello world\n", adb.shell("echo hello world"))
                assertEquals("echo hello world", seen)
                assertEquals("hello world\n", adb.shell("again")) // a second stream on one connection
            }
            assertTrue(adbd.closedByClient)
        }
    }

    @Test fun charactersSplitBetweenMessages() {
        val text = "ShellMain — سلام 😀\n"
        val bytes = text.toByteArray()
        adbd { bytes.map { byteArrayOf(it) } }.use { adbd ->
            connect(adbd).use { assertEquals(text, it.shell("x")) }
        }
    }

    @Test fun emptyOutputAndLargeOutput() {
        val big = ByteArray(1 shl 20) { 'a'.code.toByte() }
        adbd { if (it == "big") listOf(big, big) else emptyList() }.use { adbd ->
            connect(adbd).use {
                assertEquals("", it.shell("nothing"))
                assertEquals(2 shl 20, it.shell("big").length)
            }
        }
    }

    @Test fun refusedShell() {
        adbd { null }.use { adbd ->
            connect(adbd).use { adb -> assertThrows(IOException::class.java) { adb.shell("x") } }
        }
    }

    @Test fun unpairedKeyIsRecognised() {
        adbd { emptyList() }.use { adbd ->
            assertThrows(AdbConnection.NotPairedException::class.java) { connect(adbd, AdbKey.generate()) }
        }
    }

    @Test fun somethingThatIsNotAdbd() {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                server.accept().use { it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray()) }
            }
            assertThrows(IOException::class.java) { AdbConnection.connect("127.0.0.1", server.localPort, KEY) {} }
        }
    }

    companion object {
        private lateinit var KEY: AdbKey

        @BeforeClass @JvmStatic fun setUp() {
            TestTls.install()
            KEY = AdbKey.generate()
        }
    }
}
