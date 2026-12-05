package dev.simbridge.adb

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

/**
 * A minimal adb host-side connection to adbd's Wireless debugging port (`_adb-tls-connect._tcp`).
 *
 * Handshake (AOSP adb.cpp): we send CNXN in the clear; adbd answers STLS; we answer STLS and both
 * sides switch to TLS 1.3 on the same socket. adbd accepts the TLS client certificate only if its
 * public key was paired before, then sends its CNXN over TLS. After that it is the normal adb
 * stream protocol: OPEN / OKAY / WRTE / CLSE, 24-byte little-endian headers.
 *
 * One stream at a time is enough for starting the shell server; not thread-safe.
 *
 * Written while reading those AOSP sources (Apache-2.0); see android/NOTICE.
 */
internal class AdbConnection private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
    /** adbd's CNXN banner, e.g. "device::ro.product.name=…;ro.product.model=…;features=…". */
    val banner: String,
) : Closeable {

    /** adbd closed the connection after the TLS handshake, which is how it rejects an unknown key. */
    class NotPairedException(cause: Throwable) : IOException("adbd does not accept this key (not paired)", cause)

    private var nextLocalId = 1

    /**
     * Runs `shell:<command>` (no PTY, stdout and stderr merged by adbd) and streams its output to
     * [onOutput] until the command exits and adbd closes the stream.
     */
    fun shell(command: String, timeoutMs: Int = 60_000, onOutput: (String) -> Unit) {
        val localId = nextLocalId++
        socket.soTimeout = timeoutMs
        write(A_OPEN, localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))
        var remoteId = 0
        val decoder = Utf8Stream()
        while (true) {
            val msg = read()
            if (msg.arg1 != localId) continue // not our stream
            when (msg.command) {
                A_OKAY -> if (remoteId == 0) remoteId = msg.arg0
                A_WRTE -> {
                    decoder.decode(msg.payload).takeIf { it.isNotEmpty() }?.let(onOutput)
                    write(A_OKAY, localId, msg.arg0)
                }
                A_CLSE -> {
                    if (remoteId == 0) throw IOException("adbd refused to open shell: service")
                    write(A_CLSE, localId, remoteId)
                    decoder.finish().takeIf { it.isNotEmpty() }?.let(onOutput)
                    return
                }
            }
        }
    }

    /** Runs a command and returns its whole output. */
    fun shell(command: String, timeoutMs: Int = 60_000): String {
        val sb = StringBuilder()
        shell(command, timeoutMs) { sb.append(it) }
        return sb.toString()
    }

    override fun close() = socket.close()

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun write(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) =
        writeMessage(output, command, arg0, arg1, payload)

    private fun read(): Message = readMessage(input)

    companion object {
        private const val A_CNXN = 0x4e584e43
        private const val A_OPEN = 0x4e45504f
        private const val A_OKAY = 0x59414b4f
        private const val A_CLSE = 0x45534c43
        private const val A_WRTE = 0x45545257
        private const val A_AUTH = 0x48545541
        private const val A_STLS = 0x534C5453
        private const val A_VERSION = 0x01000001
        private const val A_STLS_VERSION = 0x01000000
        private const val MAX_PAYLOAD = 1024 * 1024
        private const val HEADER_SIZE = 24
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HANDSHAKE_TIMEOUT_MS = 15_000
        private const val BANNER = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,abb_exec"

        /** Connects and authenticates with our paired key. Blocking. */
        fun connect(host: String, port: Int, key: AdbKey, log: (String) -> Unit = AdbLog::i): AdbConnection {
            val plain = Socket()
            try {
                plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                plain.soTimeout = HANDSHAKE_TIMEOUT_MS
                plain.tcpNoDelay = true
                val plainOut = plain.getOutputStream()
                writeMessage(plainOut, A_CNXN, A_VERSION, MAX_PAYLOAD, BANNER.toByteArray(Charsets.UTF_8))
                val reply = readMessage(DataInputStream(plain.getInputStream()))
                when (reply.command) {
                    A_STLS -> Unit
                    A_AUTH -> throw IOException("this port wants legacy RSA auth, not TLS (not a Wireless debugging port?)")
                    else -> throw IOException("expected STLS, got 0x%08x".format(reply.command))
                }
                writeMessage(plainOut, A_STLS, A_STLS_VERSION, 0, ByteArray(0))

                val tls = key.sslContext().socketFactory.createSocket(plain, host, port, true) as SSLSocket
                tls.useClientMode = true
                tls.enabledProtocols = arrayOf("TLSv1.3")
                tls.startHandshake()
                log("connect: TLS ${tls.session.protocol} ${tls.session.cipherSuite}")

                val input = DataInputStream(tls.inputStream.buffered())
                val output = tls.outputStream
                val cnxn = try {
                    readMessage(input)
                } catch (e: SocketTimeoutException) {
                    throw e
                } catch (e: IOException) {
                    throw NotPairedException(e)
                }
                if (cnxn.command != A_CNXN) throw IOException("expected CNXN, got 0x%08x".format(cnxn.command))
                return AdbConnection(tls, input, output, String(cnxn.payload, Charsets.UTF_8).trimEnd('\u0000'))
            } catch (t: Throwable) {
                plain.close()
                throw t
            }
        }

        private fun writeMessage(out: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
            buf.putInt(payload.sumOf { it.toInt() and 0xff }) // ignored by adbd since A_VERSION_SKIP_CHECKSUM
            buf.putInt(command.inv())
            buf.put(payload)
            out.write(buf.array())
            out.flush()
        }

        private fun readMessage(input: InputStream): Message {
            val data = input as? DataInputStream ?: DataInputStream(input)
            val header = ByteArray(HEADER_SIZE).also(data::readFully)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buf.getInt()
            val arg0 = buf.getInt()
            val arg1 = buf.getInt()
            val length = buf.getInt()
            buf.getInt() // checksum
            val magic = buf.getInt()
            if (magic != command.inv()) throw IOException("bad adb message magic")
            if (length < 0 || length > MAX_PAYLOAD) throw IOException("bad adb payload length $length")
            return Message(command, arg0, arg1, ByteArray(length).also(data::readFully))
        }
    }
}
