package dev.simbridge.adb

import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * The adbd side of pairing for one connection (SPAKE2 bob), as in AOSP pairing_connection: both
 * sides write first, then read. Built on our own Spake2, so tests against it alone only show
 * self-consistency; AdbInteropTest shows that the real adb accepts it.
 */
internal class FakePairingServer(
    private val code: String,
    private val guid: String = "adb-FAKE-000000",
    private val misbehave: Misbehave = Misbehave.NONE,
) : Closeable {
    enum class Misbehave { NONE, GARBAGE_SPAKE2_MSG, WRONG_VERSION, HUGE_PACKET, CLOSE_AFTER_SPAKE2, SWITCH_TLS_SESSION }

    class Received(
        val peerInfo: ByteArray?,
        val password: ByteArray,
        val bobRandom: ByteArray,
        val bobMsg: ByteArray,
        val aliceMsg: ByteArray,
        val alicePeerInfo: ByteArray,
    ) {
        /** The public key string in their PeerInfo. */
        val publicKey: String? get() = peerInfo?.let { String(it, 1, it.drop(1).indexOf(0)) }
    }

    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val received = CompletableFuture<Received>()

    private val worker = thread(isDaemon = true) {
        try {
            received.complete(serve())
        } catch (t: Throwable) {
            received.completeExceptionally(t)
        }
    }

    private fun serve(): Received {
        val plain = server.accept().apply { soTimeout = 10_000 }
        val tls = TestTls.serverContext { true }.socketFactory.createSocket(plain, null, port, true) as SSLSocket
        tls.use {
            tls.useClientMode = false
            tls.needClientAuth = true
            tls.enabledProtocols = arrayOf("TLSv1.3")
            tls.startHandshake()
            val exported = TestTls.export(tls, PairingClient.EXPORTED_KEY_LABEL, PairingClient.EXPORTED_KEY_SIZE)!!
            if (misbehave == Misbehave.SWITCH_TLS_SESSION) exported[0] = (exported[0] + 1).toByte()
            val password = code.toByteArray() + exported
            val input = DataInputStream(tls.inputStream)

            val random = ByteArray(64).also { java.security.SecureRandom().nextBytes(it) }
            val spake = Spake2(Spake2.Role.BOB, PairingClient.SERVER_NAME, PairingClient.CLIENT_NAME, FixedRandom(random))
            val bobMsg = spake.generateMessage(password)
            val sent = if (misbehave == Misbehave.GARBAGE_SPAKE2_MSG) toLittleEndian(EdPoint.P, 32) else bobMsg
            write(tls, PairingClient.TYPE_SPAKE2_MSG, sent)
            val aliceMsg = read(input, PairingClient.TYPE_SPAKE2_MSG)
            val cipher = PairingClient.PairingCipher(spake.processMessage(aliceMsg)!!)
            if (misbehave == Misbehave.CLOSE_AFTER_SPAKE2) error("closing")

            val info = ByteArray(PairingClient.PEER_INFO_SIZE)
            info[0] = 1 // ADB_DEVICE_GUID
            guid.toByteArray().copyInto(info, 1)
            write(tls, PairingClient.TYPE_PEER_INFO, cipher.encrypt(info))
            val alicePeerInfo = read(input, PairingClient.TYPE_PEER_INFO)
            val peerInfo = cipher.decrypt(alicePeerInfo)
            return Received(peerInfo, password, random, bobMsg, aliceMsg, alicePeerInfo)
        }
    }

    private fun write(tls: SSLSocket, type: Byte, payload: ByteArray) {
        val version: Byte = if (misbehave == Misbehave.WRONG_VERSION) 2 else 1
        val size = if (misbehave == Misbehave.HUGE_PACKET) Int.MAX_VALUE else payload.size
        tls.outputStream.write(ByteBuffer.allocate(6).put(version).put(type).putInt(size).array() + payload)
        tls.outputStream.flush()
    }

    private fun read(input: DataInputStream, type: Byte): ByteArray {
        check(input.readByte() == 1.toByte()) { "version" }
        check(input.readByte() == type) { "type" }
        val size = input.readInt()
        check(size in 1..16384) { "size" }
        return ByteArray(size).also(input::readFully)
    }

    override fun close() {
        server.close()
        worker.join(5_000)
    }
}
