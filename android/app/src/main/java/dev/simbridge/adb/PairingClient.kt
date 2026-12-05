package dev.simbridge.adb

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Client side of adb's Wireless debugging pairing ("Pair device with pairing code"), as in AOSP
 * packages/modules/adb pairing_connection + pairing_auth:
 *
 *  1. TLS 1.3, both sides present a certificate, neither verifies it.
 *  2. password = the 6 digits + 64 bytes exported from the TLS session (label "adb-label\0"),
 *     so a man in the middle that terminates TLS cannot complete step 3.
 *  3. SPAKE2 (we are alice, names "adb pair client\0" / "adb pair server\0").
 *     Packet = u8 version(1), u8 type(0 = SPAKE2_MSG, 1 = PEER_INFO), u32 big-endian size, payload.
 *  4. Each side sends an 8192-byte PeerInfo encrypted with AES-128-GCM, key = HKDF-SHA256(SPAKE2
 *     key, info "adb pairing_auth aes-128-gcm key"), nonce = per-direction counter (little-endian).
 *     Ours carries our adb public key; adbd answers with its GUID. With a wrong code neither side
 *     can decrypt the other's PeerInfo: we fail on adbd's, or see adbd close the connection.
 *
 * Written while reading those AOSP sources (Apache-2.0); see android/NOTICE.
 */
internal class PairingClient(
    private val key: AdbKey,
    private val tls: PairingTls.Opener = PairingTls.ofThisAndroid,
    private val log: (String) -> Unit = AdbLog::i,
) {
    open class PairingException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** The other side used a different code (adbd has no more specific answer than this). */
    class WrongCodeException(cause: Throwable? = null) : PairingException("the pairing code was not accepted", cause)

    /** Pairs with adbd's pairing service; returns adbd's GUID (it contains the serial number: don't log it). */
    fun pair(host: String, port: Int, code: String, publicKeyName: String): String {
        require(PairingCode.isValid(code)) { "not a pairing code" }
        return pairWith(host, port, code, publicKeyName)
    }

    /** The same with a password of any length, as after a QR code. */
    fun pairWith(host: String, port: Int, code: String, publicKeyName: String): String {
        require(code.length in PairingCode.LENGTH..64 && code.all { it in '!'..'~' }) { "not a password" }
        val plain = Socket()
        try {
            return pair(plain, host, port, code, publicKeyName)
        } finally {
            plain.close()
        }
    }

    private fun pair(plain: Socket, host: String, port: Int, code: String, publicKeyName: String): String {
        plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plain.soTimeout = READ_TIMEOUT_MS
        plain.tcpNoDelay = true
        tls.open(key, plain, host, port).use { connection ->
            log("pairing: TLS ${connection.name}")

            val exported = connection.export(EXPORTED_KEY_LABEL, EXPORTED_KEY_SIZE)
                ?: throw PairingException("TLS keying material export not supported")
            val password = code.toByteArray(Charsets.US_ASCII) + exported

            val input = DataInputStream(connection.input.buffered())
            val output = connection.output

            val spake = Spake2(Spake2.Role.ALICE, CLIENT_NAME, SERVER_NAME)
            val ourMsg = spake.generateMessage(password)
            password.fill(0)
            writePacket(output, TYPE_SPAKE2_MSG, ourMsg)
            val theirMsg = readPacket(input, TYPE_SPAKE2_MSG, "SPAKE2 message")
            val spakeKey = spake.processMessage(theirMsg)
                ?: throw PairingException("adbd sent an invalid SPAKE2 message")
            val cipher = PairingCipher(spakeKey)

            val peerInfo = ByteArray(PEER_INFO_SIZE)
            peerInfo[0] = PEER_RSA_PUB_KEY
            val pub = key.adbPublicKey(publicKeyName).toByteArray(Charsets.UTF_8)
            check(pub.size < PEER_INFO_SIZE - 1)
            pub.copyInto(peerInfo, 1)
            writePacket(output, TYPE_PEER_INFO, cipher.encrypt(peerInfo))

            val reply = try {
                readPacket(input, TYPE_PEER_INFO, "peer info")
            } catch (e: SocketTimeoutException) {
                throw PairingException("adbd did not answer in time", e)
            } catch (e: ProtocolException) {
                throw e
            } catch (e: IOException) {
                throw WrongCodeException(e)
            }
            val theirInfo = cipher.decrypt(reply) ?: throw WrongCodeException()
            if (theirInfo.size != PEER_INFO_SIZE) throw PairingException("bad peer info size ${theirInfo.size}")
            val end = theirInfo.indexOfFirst(1) { it == 0.toByte() }
            return String(theirInfo, 1, end - 1, Charsets.UTF_8)
        }
    }

    /** The peer answered, but not with what the protocol allows; not a sign of a wrong code. */
    private class ProtocolException(message: String) : PairingException(message)

    private fun writePacket(out: java.io.OutputStream, type: Byte, payload: ByteArray) {
        val header = ByteBuffer.allocate(HEADER_SIZE).put(VERSION).put(type).putInt(payload.size).array()
        out.write(header + payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream, expectedType: Byte, what: String): ByteArray {
        val header = ByteArray(HEADER_SIZE)
        try {
            input.readFully(header)
        } catch (e: EOFException) {
            throw PairingException("connection closed while waiting for $what", e)
        }
        val buf = ByteBuffer.wrap(header)
        val version = buf.get()
        val type = buf.get()
        val size = buf.getInt()
        if (version != VERSION) throw ProtocolException("unsupported pairing version $version")
        if (type != expectedType) throw ProtocolException("expected packet type $expectedType, got $type")
        if (size <= 0 || size > MAX_PAYLOAD) throw ProtocolException("bad payload size $size")
        return ByteArray(size).also(input::readFully)
    }

    /** AES-128-GCM with HKDF-derived key and per-direction 64-bit little-endian counters. */
    internal class PairingCipher(spakeKey: ByteArray) {
        private val key = SecretKeySpec(hkdfSha256(spakeKey, HKDF_INFO, 16), "AES")
        private var encCounter = 0L
        private var decCounter = 0L

        fun encrypt(plain: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(encCounter++)))
            doFinal(plain)
        }

        fun decrypt(sealed: ByteArray): ByteArray? = runCatching {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(decCounter++)))
                doFinal(sealed)
            }
        }.getOrNull()

        private fun nonce(counter: Long): ByteArray =
            ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(counter).array()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        const val EXPORTED_KEY_LABEL = "adb-label\u0000" // sizeof("adb-label") in C
        const val EXPORTED_KEY_SIZE = 64
        const val VERSION: Byte = 1
        const val TYPE_SPAKE2_MSG: Byte = 0
        const val TYPE_PEER_INFO: Byte = 1
        private const val PEER_RSA_PUB_KEY: Byte = 0
        private const val HEADER_SIZE = 6
        const val PEER_INFO_SIZE = 8192
        private const val MAX_PAYLOAD = PEER_INFO_SIZE * 2
        val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
        private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)

        /** RFC 5869 with an empty salt (= HashLen zero bytes), as BoringSSL's HKDF(salt=NULL). */
        fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
            require(length <= 32)
            val extract = Mac.getInstance("HmacSHA256")
            extract.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            val prk = extract.doFinal(ikm)
            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            expand.update(info)
            expand.update(1)
            return expand.doFinal().copyOf(length)
        }
    }
}

private fun ByteArray.indexOfFirst(from: Int, predicate: (Byte) -> Boolean): Int {
    for (i in from until size) if (predicate(this[i])) return i
    return size
}
