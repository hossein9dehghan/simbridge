package dev.simbridge.adb

import android.net.ssl.SSLSockets
import android.os.Build
import dev.simbridge.protocol.crypto.P256
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/** What adb's pairing needs of TLS 1.3: a connection on which we show our certificate, and bytes that only its two ends have (RFC 5705). */
internal interface PairingTls : Closeable {
    val input: InputStream
    val output: OutputStream

    /** For the log. */
    val name: String
    fun export(label: String, length: Int): ByteArray?

    fun interface Opener {
        fun open(key: AdbKey, plain: Socket, host: String, port: Int): PairingTls
    }

    companion object {
        /** The exporter is public since Android 12. On 11 it is there, but closed to apps. */
        val ofThisAndroid get() = if (Build.VERSION.SDK_INT >= 31) platform { s, label, length -> SSLSockets.exportKeyingMaterial(s, label, null, length) } else Opener { key, plain, _, _ -> SmallTls(key, plain) }

        fun platform(export: (SSLSocket, String, Int) -> ByteArray?) = Opener { key, plain, host, port ->
            val socket = key.sslContext().socketFactory.createSocket(plain, host, port, true) as SSLSocket
            try {
                socket.useClientMode = true
                socket.enabledProtocols = arrayOf("TLSv1.3")
                socket.startHandshake()
            } catch (e: IOException) {
                socket.close()
                throw e
            }
            object : PairingTls {
                override val input: InputStream get() = socket.inputStream
                override val output: OutputStream get() = socket.outputStream
                override val name get() = "${socket.session.protocol} ${socket.session.cipherSuite}"
                override fun export(label: String, length: Int) = export(socket, label, length)
                override fun close() = socket.close()
            }
        }
    }
}

/**
 * A client of TLS 1.3 (RFC 8446) for [PairingClient] on Android 11 and nothing else: P-256, AES-128-GCM with SHA-256, an RSA certificate of ours. Does not look at the
 * server's certificate, as adb itself does not: whoever it is cannot have the same [export] on another connection, and so not the pairing password (see PairingClient).
 */
internal class SmallTls(private val key: AdbKey, private val socket: Socket) : PairingTls {
    private class Direction(secret: ByteArray) {
        private val key = SecretKeySpec(expandLabel(secret, "key", NOTHING, 16), "AES")
        private val iv = expandLabel(secret, "iv", NOTHING, 12)
        private var count = 0L

        private fun cipher(mode: Int, header: ByteArray): Cipher {
            val nonce = iv.copyOf()
            for (i in 0 until 8) nonce[11 - i] = (nonce[11 - i].toInt() xor (count ushr 8 * i).toInt()).toByte()
            count++
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, key, GCMParameterSpec(128, nonce))
                updateAAD(header)
            }
        }

        fun seal(header: ByteArray, plain: ByteArray): ByteArray = cipher(Cipher.ENCRYPT_MODE, header).doFinal(plain)
        fun open(header: ByteArray, sealed: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE, header).doFinal(sealed)
    }

    private val wire = DataInputStream(socket.getInputStream().buffered())
    private val out = socket.getOutputStream()
    private val transcript = MessageDigest.getInstance("SHA-256")
    private var reads: Direction? = null
    private var writes: Direction? = null
    private var handshake = NOTHING
    private val exporter: ByteArray

    override val name get() = "TLSv1.3 TLS_AES_128_GCM_SHA256 (own)"

    init {
        exporter = try {
            shake()
        } catch (e: RuntimeException) { // what it sent was not what it should be
            throw IOException("TLS handshake failed", e)
        } catch (e: GeneralSecurityException) {
            throw IOException("TLS handshake failed", e)
        }
    }

    // --- Handshake

    private fun shake(): ByteArray {
        val ours = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        send(CLIENT_HELLO, hello(P256.encodePublicKey(ours.public as ECPublicKey)))
        val theirs = P256.decodePublicKey(keyShare(receive(SERVER_HELLO)))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(ours.private)
            doPhase(theirs, true)
            generateSecret()
        }
        val zeros = ByteArray(HASH)
        val handshakeSecret = hmac(derive(hmac(zeros, zeros), "derived", EMPTY_HASH), shared)
        val client = derive(handshakeSecret, "c hs traffic", hash())
        val server = derive(handshakeSecret, "s hs traffic", hash())
        check(handshake.isEmpty()) // nothing may follow in a record that was not protected
        reads = Direction(server)

        receive(ENCRYPTED_EXTENSIONS)
        val request = ByteBuffer.wrap(receive(CERTIFICATE_REQUEST))
        val context = request.bytes(request.byte())
        check(RSA_PSS_SHA256 in schemes(request)) { "no RSA-PSS" }
        receive(CERTIFICATE)
        receive(CERTIFICATE_VERIFY)
        val expected = hmac(expandLabel(server, "finished", NOTHING, HASH), hash())
        if (!MessageDigest.isEqual(expected, receive(FINISHED))) throw IOException("TLS: not finished as it began")
        check(handshake.isEmpty())

        val master = hmac(derive(handshakeSecret, "derived", EMPTY_HASH), zeros)
        val here = hash()
        val exporter = derive(master, "exp master", here)
        writes = Direction(client)
        val certificate = key.certificate.encoded
        send(CERTIFICATE, sized(1, context) + sized(3, sized(3, certificate) + sized(2, NOTHING)))
        val signature = key.signPss(ByteArray(64) { ' '.code.toByte() } + "TLS 1.3, client CertificateVerify\u0000".toByteArray(Charsets.US_ASCII) + hash())
        send(CERTIFICATE_VERIFY, u16(RSA_PSS_SHA256) + sized(2, signature))
        send(FINISHED, hmac(expandLabel(client, "finished", NOTHING, HASH), hash()))
        writes = Direction(derive(master, "c ap traffic", here))
        reads = Direction(derive(master, "s ap traffic", here))
        return exporter
    }

    private fun hello(share: ByteArray): ByteArray {
        val extensions = extension(SUPPORTED_VERSIONS, sized(1, u16(TLS13))) +
            extension(SUPPORTED_GROUPS, sized(2, u16(SECP256R1))) +
            extension(SIGNATURE_ALGORITHMS, sized(2, u16(RSA_PSS_SHA256) + u16(ECDSA_P256_SHA256) + u16(RSA_PKCS1_SHA256))) +
            extension(KEY_SHARE, sized(2, u16(SECP256R1) + sized(2, share)))
        val random = ByteArray(32).also(SecureRandom()::nextBytes)
        return u16(TLS12) + random + sized(1, NOTHING) + sized(2, u16(AES_128_GCM_SHA256)) + byteArrayOf(1, 0) + sized(2, extensions)
    }

    /** Its public key, if it chose what we offered. */
    private fun keyShare(body: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(body)
        check(b.short() == TLS12)
        val random = b.bytes(32)
        check(!random.contentEquals(RETRY)) { "asked for another group" }
        b.bytes(b.byte())
        check(b.short() == AES_128_GCM_SHA256 && b.byte() == 0)
        val found = extensions(b)
        check(found[SUPPORTED_VERSIONS]?.contentEquals(u16(TLS13)) == true) { "not TLS 1.3" }
        val share = ByteBuffer.wrap(checkNotNull(found[KEY_SHARE]))
        check(share.short() == SECP256R1)
        return share.bytes(share.short())
    }

    private fun schemes(b: ByteBuffer): List<Int> {
        val list = ByteBuffer.wrap(checkNotNull(extensions(b)[SIGNATURE_ALGORITHMS]))
        return List(list.short() / 2) { list.short() }
    }

    private fun extensions(b: ByteBuffer): Map<Int, ByteArray> {
        val all = ByteBuffer.wrap(b.bytes(b.short()))
        return buildMap { while (all.hasRemaining()) put(all.short(), all.bytes(all.short())) }
    }

    private fun send(type: Int, body: ByteArray) {
        val message = byteArrayOf(type.toByte()) + sized(3, body)
        transcript.update(message)
        write(HANDSHAKE, message)
    }

    private fun receive(type: Int): ByteArray {
        while (true) {
            if (handshake.size >= 4) {
                val b = ByteBuffer.wrap(handshake)
                val found = b.byte()
                val size = (b.byte() shl 16) or b.short()
                if (found != type || size > MOST_HANDSHAKE) throw IOException("TLS: expected message $type, got $found")
                if (b.remaining() >= size) {
                    val end = 4 + size
                    transcript.update(handshake, 0, end)
                    return handshake.copyOfRange(4, end).also { handshake = handshake.copyOfRange(end, handshake.size) }
                }
            }
            val (kind, content) = read() ?: throw EOFException("TLS: closed in the handshake")
            if (kind != HANDSHAKE || content.isEmpty()) throw IOException("TLS: expected a handshake, got $kind")
            handshake += content
        }
    }

    private fun hash(): ByteArray = (transcript.clone() as MessageDigest).digest()

    override fun export(label: String, length: Int): ByteArray = expandLabel(derive(exporter, label, EMPTY_HASH), "exporter", EMPTY_HASH, length)

    // --- Records

    private fun write(type: Int, content: ByteArray) {
        val direction = writes
        val header: ByteArray
        val body: ByteArray
        if (direction == null) {
            body = content
            header = header(type, body.size)
        } else {
            header = header(APPLICATION, content.size + 1 + TAG)
            body = direction.seal(header, content + type.toByte())
        }
        out.write(header + body)
        out.flush()
    }

    private fun header(type: Int, size: Int) = byteArrayOf(type.toByte()) + u16(TLS12) + u16(size)

    /** The next record that counts; null: it ended. */
    private fun read(): Pair<Int, ByteArray>? {
        while (true) {
            val header = ByteArray(5)
            wire.readFully(header)
            val b = ByteBuffer.wrap(header)
            val outer = b.byte()
            b.short()
            val size = b.short()
            if (size > MOST_RECORD + 256) throw IOException("TLS: record too long")
            val body = ByteArray(size).also(wire::readFully)
            if (outer == CHANGE_CIPHER_SPEC && body.contentEquals(byteArrayOf(1))) continue // means nothing in TLS 1.3
            val direction = reads
            var type = outer
            var content = body
            if (direction != null) {
                if (outer != APPLICATION) throw IOException("TLS: record $outer is not protected")
                val plain = try {
                    direction.open(header, body)
                } catch (e: GeneralSecurityException) {
                    throw IOException("TLS: record does not open", e)
                }
                val last = plain.indexOfLast { it != 0.toByte() }
                if (last < 0) throw IOException("TLS: empty record")
                type = plain[last].toInt()
                content = plain.copyOf(last)
            }
            if (type != ALERT) return type to content
            if (content.size == 2 && content[1].toInt() == CLOSE_NOTIFY) return null
            throw IOException("TLS: alert ${content.lastOrNull()}")
        }
    }

    override val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            for (from in off until off + len step MOST_RECORD) write(APPLICATION, b.copyOfRange(from, minOf(from + MOST_RECORD, off + len)))
        }
    }

    override val input = object : InputStream() {
        private var rest = NOTHING
        private var at = 0

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (at == rest.size) {
                val (type, content) = read(APPLICATION) ?: return -1
                if (type != APPLICATION) continue
                rest = content
                at = 0
            }
            val n = minOf(len, rest.size - at)
            rest.copyInto(b, off, at, at + n)
            at += n
            return n
        }

        /** Tickets for later connections come in between, and are of no use. New keys are not asked for in so short a time. */
        private fun read(wanted: Int): Pair<Int, ByteArray>? {
            val record = this@SmallTls.read() ?: return null
            if (record.first != wanted && !(record.first == HANDSHAKE && record.second.firstOrNull()?.toInt() == NEW_SESSION_TICKET)) throw IOException("TLS: unexpected record ${record.first}")
            return record
        }
    }

    override fun close() = socket.close()

    private companion object {
        val NOTHING = ByteArray(0)
        val EMPTY_HASH: ByteArray = MessageDigest.getInstance("SHA-256").digest()
        const val HASH = 32
        const val TAG = 16
        const val MOST_RECORD = 16_384
        const val MOST_HANDSHAKE = 64 * 1024

        // Records
        const val CHANGE_CIPHER_SPEC = 20
        const val ALERT = 21
        const val HANDSHAKE = 22
        const val APPLICATION = 23
        const val CLOSE_NOTIFY = 0

        // Handshake messages
        const val CLIENT_HELLO = 1
        const val SERVER_HELLO = 2
        const val NEW_SESSION_TICKET = 4
        const val ENCRYPTED_EXTENSIONS = 8
        const val CERTIFICATE = 11
        const val CERTIFICATE_REQUEST = 13
        const val CERTIFICATE_VERIFY = 15
        const val FINISHED = 20

        // Extensions
        const val SUPPORTED_GROUPS = 10
        const val SIGNATURE_ALGORITHMS = 13
        const val SUPPORTED_VERSIONS = 43
        const val KEY_SHARE = 51

        const val TLS12 = 0x0303
        const val TLS13 = 0x0304
        const val AES_128_GCM_SHA256 = 0x1301
        const val SECP256R1 = 0x0017
        const val RSA_PKCS1_SHA256 = 0x0401
        const val ECDSA_P256_SHA256 = 0x0403
        const val RSA_PSS_SHA256 = 0x0804

        /** The random of a HelloRetryRequest. */
        val RETRY: ByteArray = MessageDigest.getInstance("SHA-256").digest("HelloRetryRequest".toByteArray())

        fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        fun sized(lengthBytes: Int, body: ByteArray) = ByteArray(lengthBytes) { (body.size shr 8 * (lengthBytes - 1 - it)).toByte() } + body
        fun extension(type: Int, body: ByteArray) = u16(type) + sized(2, body)

        fun ByteBuffer.byte() = get().toInt() and 0xff
        fun ByteBuffer.short() = getShort().toInt() and 0xffff
        fun ByteBuffer.bytes(n: Int) = ByteArray(n).also { get(it) }

        /** Also HKDF-Extract, where [key] is the salt. */
        fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

        fun expandLabel(secret: ByteArray, label: String, context: ByteArray, length: Int): ByteArray {
            val info = u16(length) + sized(1, "tls13 $label".toByteArray(Charsets.US_ASCII)) + sized(1, context)
            var block = NOTHING
            var out = NOTHING
            var i = 1
            while (out.size < length) {
                block = hmac(secret, block + info + (i++).toByte())
                out += block
            }
            return out.copyOf(length)
        }

        fun derive(secret: ByteArray, label: String, hash: ByteArray) = expandLabel(secret, label, hash, HASH)
    }
}
