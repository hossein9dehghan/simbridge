package dev.simbridge.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Against Conscrypt, whose TLS is BoringSSL's, as adbd's is. */
class SmallTlsTest {
    private fun <T> serve(accept: Boolean = true, protocol: String = "TLSv1.3", suites: Array<String>? = null, use: (SSLSocket) -> T): Pair<Int, CompletableFuture<T>> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val result = CompletableFuture<T>()
        thread(isDaemon = true) {
            try {
                server.use {
                    val plain = it.accept().apply { soTimeout = 10_000 }
                    val tls = TestTls.serverContext { accept }.socketFactory.createSocket(plain, null, it.localPort, true) as SSLSocket
                    tls.useClientMode = false
                    tls.needClientAuth = true
                    tls.enabledProtocols = arrayOf(protocol)
                    if (suites != null) tls.enabledCipherSuites = suites
                    tls.startHandshake()
                    tls.use { result.complete(use(tls)) }
                }
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        return server.localPort to result
    }

    private fun connect(port: Int) = SmallTls(KEY, Socket("127.0.0.1", port).apply { soTimeout = 10_000 })

    /** A server that answers with these bytes, whatever is said. */
    private fun raw(bytes: ByteArray): Int {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            server.use {
                it.accept().use { s ->
                    s.getInputStream().read()
                    s.getOutputStream().write(bytes)
                    s.shutdownOutput()
                    while (s.getInputStream().read() >= 0) Unit
                }
            }
        }
        return server.localPort
    }

    @Test fun bothEndsExportTheSame() {
        val (port, theirs) = serve { listOf(TestTls.export(it, "adb-label\u0000", 64)!!, TestTls.export(it, "x", 7)!!) to it.session.peerCertificates[0].encoded }
        connect(port).use {
            val (exported, certificate) = theirs.get(10, TimeUnit.SECONDS)
            assertArrayEquals(exported[0], it.export("adb-label\u0000", 64))
            assertArrayEquals(exported[1], it.export("x", 7))
            assertArrayEquals(KEY.certificate.encoded, certificate)
            assertFalse(it.name.contains(KEY.adbPublicKeyBase64.take(20)))
        }
    }

    @Test fun eachConnectionExportsSomethingElse() {
        val all = List(2) { serve { }.let { (port, _) -> connect(port).use { t -> t.export("adb-label\u0000", 64).toList() } } }
        assertEquals(2, all.toSet().size)
    }

    @Test fun manyBytesBothWays() {
        val sent = ByteArray(100_000) { (it * 7).toByte() }
        val (port, done) = serve {
            val got = ByteArray(sent.size)
            DataInputStream(it.inputStream).readFully(got)
            it.outputStream.write(got)
            it.outputStream.flush()
            it.close()
            got
        }
        connect(port).use {
            it.output.write(sent)
            val back = ByteArray(sent.size)
            DataInputStream(it.input).readFully(back)
            assertArrayEquals(sent, back)
            assertArrayEquals(sent, done.get(10, TimeUnit.SECONDS))
            assertEquals("closed", -1, it.input.read())
        }
    }

    @Test fun aRefusedCertificateIsSeenWhenReading() {
        val (port, theirs) = serve(accept = false) { }
        assertThrows(IOException::class.java) { connect(port).use { it.input.read() } }
        assertThrows(ExecutionException::class.java) { theirs.get(10, TimeUnit.SECONDS) }
    }

    @Test fun onlyTls13WithOurSuite() {
        assertThrows(IOException::class.java) { connect(serve(protocol = "TLSv1.2") { }.first) }
    }

    @Test fun nonsense() {
        val hello = byteArrayOf(22, 3, 3, 0, 4, 2, 0, 0, 0)
        for (bytes in listOf(
            ByteArray(0), ByteArray(4), "HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray(), hello,
            byteArrayOf(21, 3, 3, 0, 2, 2, 40), byteArrayOf(21, 3, 3, 0, 2, 1, 0), byteArrayOf(22, 3, 3, 0, 0),
            byteArrayOf(22, 3, 3, 0, 4, 2, -1, -1, -1), byteArrayOf(22, 3, 3, -1, -1), byteArrayOf(23, 3, 3, 0, 1, 0),
        )) assertThrows(bytes.toList().toString(), IOException::class.java) { connect(raw(bytes)) }
    }

    /** Every byte that the server says in its handshake counts. */
    @Test fun aChangedByteEndsIt() {
        for (at in listOf(5 + 4 + 2 + 3, 60, 100, 128, 133, 139, 200, 400, 700, 900)) {
            val (port, _) = serve { }
            val proxy = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            thread(isDaemon = true) {
                runCatching {
                    val client = proxy.accept()
                    val server = Socket("127.0.0.1", port)
                    thread(isDaemon = true) { runCatching { client.getInputStream().copyTo(server.getOutputStream()) } }
                    var seen = 0
                    val input = server.getInputStream()
                    while (true) {
                        val b = input.read()
                        if (b < 0) break
                        client.getOutputStream().write(if (seen++ == at) b xor 1 else b)
                    }
                    client.close()
                }
            }
            val e = assertThrows("byte $at", IOException::class.java) { connect(proxy.localPort).use { it.input.read() } }
            assertTrue("byte $at: $e", e.message.orEmpty().isNotEmpty() || e is java.io.EOFException)
            proxy.close()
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
