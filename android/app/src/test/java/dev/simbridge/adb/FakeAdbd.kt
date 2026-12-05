package dev.simbridge.adb

import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.PublicKey
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A tiny adbd with Wireless debugging: CNXN, STLS, TLS 1.3 with client auth, CNXN, and `shell:`
 * answered by [shell] (the chunks of its output). AdbInteropTest shows that the real adb client
 * accepts it, so AdbConnection is tested against something adb-compatible.
 */
internal class FakeAdbd(
    private val accepts: (PublicKey) -> Boolean,
    private val shell: (command: String) -> List<ByteArray>?,
) : Closeable {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    @Volatile var closedByClient = false

    private val acceptor = thread(isDaemon = true) {
        while (true) {
            val plain = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) { runCatching { plain.use { serve(it) } } }
        }
    }

    private class Msg(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun serve(plain: java.net.Socket) {
        check(read(plain.getInputStream()).command == CNXN)
        write(plain.getOutputStream(), STLS, 0x01000000, 0)
        check(read(plain.getInputStream()).command == STLS)
        val tls = TestTls.serverContext { accepts(it.publicKey) }.socketFactory.createSocket(plain, null, port, true) as SSLSocket
        tls.useClientMode = false
        tls.needClientAuth = true
        tls.enabledProtocols = arrayOf("TLSv1.3")
        tls.startHandshake()
        val input = tls.inputStream
        val output = tls.outputStream
        // No features: a real adb then uses plain "shell:" like we do.
        write(output, CNXN, 0x01000001, 1 shl 20, "device::ro.product.name=fake;ro.product.model=Fake;ro.product.device=fake;features=".toByteArray())
        var nextId = 100
        while (true) {
            val open = read(input)
            if (open.command != OPEN) continue
            val destination = String(open.payload).trimEnd('\u0000')
            val chunks = if (destination.startsWith("shell:")) shell(destination.removePrefix("shell:")) else null
            if (chunks == null) {
                write(output, CLSE, 0, open.arg0)
                continue
            }
            val id = nextId++
            write(output, OKAY, id, open.arg0)
            for (chunk in chunks) {
                write(output, WRTE, id, open.arg0, chunk)
                do { val m = read(input) } while (m.command != OKAY || m.arg1 != id)
            }
            write(output, CLSE, id, open.arg0)
            val close = read(input)
            closedByClient = close.command == CLSE && close.arg1 == id
        }
    }

    private fun write(out: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
        val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
        buf.putInt(payload.sumOf { it.toInt() and 0xff }).putInt(command.inv()).put(payload)
        out.write(buf.array())
        out.flush()
    }

    private fun read(input: InputStream): Msg {
        val data = DataInputStream(input)
        val buf = ByteBuffer.wrap(ByteArray(24).also(data::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        val msg = IntArray(6) { buf.getInt() }
        check(msg[5] == msg[0].inv()) { "magic" }
        val payload = ByteArray(msg[3]).also(data::readFully)
        return Msg(msg[0], msg[1], msg[2], payload)
    }

    override fun close() {
        server.close()
        acceptor.join(5_000)
    }

    private companion object {
        fun tag(s: String) = ByteBuffer.wrap(s.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).getInt()
        val CNXN = tag("CNXN")
        val STLS = tag("STLS")
        val OPEN = tag("OPEN")
        val OKAY = tag("OKAY")
        val WRTE = tag("WRTE")
        val CLSE = tag("CLSE")
    }
}
