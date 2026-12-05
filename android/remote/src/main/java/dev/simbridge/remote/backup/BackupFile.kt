package dev.simbridge.remote.backup

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The encrypted file of `docs/backup-format.md`, the iPhone's own: a header, then pieces sealed with AES-GCM under a key made from the user's passphrase.
 * Pieces cannot be left out, reordered or cut off at the end without being noticed. PBKDF2 is written out here, so that the bytes of the passphrase are exactly UTF-8 of NFKC.
 */
object BackupFile {
    class Problem(val kind: Kind) : IOException(kind.name) {
        enum class Kind {
            /** Not a file of this app. */
            NOT_OURS,

            /** Made by a later version. */
            TOO_NEW,

            /** The passphrase is wrong, or the file was changed: the two cannot be told apart. */
            CANNOT_OPEN,

            /** It can be opened, but what is in it is not what it should be. */
            DAMAGED,
            TOO_LARGE,
        }
    }

    const val EXTENSION = "simbridgebackup"
    private val MAGIC = "SBBK".toByteArray()
    private const val VERSION: Byte = 1
    private const val DERIVATION: Byte = 1
    const val ITERATIONS = 600_000

    /** What is read: no file may make this phone calculate for minutes. */
    val READABLE = 100_000..5_000_000
    private const val SALT = 16
    const val HEADER = 26
    const val PIECE = 256 shl 10
    private const val TAG = 16
    const val LARGEST = 1L shl 30
    const val SHORTEST_PASSPHRASE = 8

    fun header(salt: ByteArray, iterations: Int): ByteArray = ByteBuffer.allocate(HEADER).put(MAGIC).put(VERSION).put(DERIVATION).putInt(iterations).put(salt).array()

    /** PBKDF2-HMAC-SHA256, 32 bytes. */
    fun key(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        // The same letters from another keyboard.
        val secret = Normalizer.normalize(passphrase, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        // An empty key is not allowed by SecretKeySpec; a single zero byte gives the same HMAC.
        mac.init(SecretKeySpec(if (secret.isEmpty()) byteArrayOf(0) else secret, "HmacSHA256"))
        var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
        val out = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }

    private fun nonce(piece: Long) = ByteBuffer.allocate(12).putInt(0).putLong(piece).array()

    /** Writes lines into pieces. [finish] at the end, or the file is incomplete. */
    class Writer(private val out: OutputStream, passphrase: String, iterations: Int = ITERATIONS, random: SecureRandom = SecureRandom()) {
        private val header: ByteArray
        private val key: SecretKeySpec
        private val buffer = ByteArrayOutputStream()
        private var piece = 0L

        init {
            val salt = ByteArray(SALT).also(random::nextBytes)
            header = header(salt, iterations)
            key = SecretKeySpec(key(passphrase, salt, iterations), "AES")
            out.write(header)
        }

        fun line(text: String) {
            buffer.write(text.toByteArray(Charsets.UTF_8))
            buffer.write('\n'.code)
            while (buffer.size() > PIECE) {
                val all = buffer.toByteArray()
                seal(all.copyOfRange(0, PIECE), last = false)
                buffer.reset()
                buffer.write(all, PIECE, all.size - PIECE)
            }
        }

        fun finish() {
            seal(buffer.toByteArray(), last = true)
            buffer.reset()
            out.flush()
        }

        private fun seal(plain: ByteArray, last: Boolean) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce(piece++)))
            cipher.updateAAD(header + byteArrayOf(if (last) 1 else 0))
            val sealed = cipher.doFinal(plain)
            out.write(ByteBuffer.allocate(4).putInt(sealed.size).array())
            out.write(sealed)
        }
    }

    /** Reads the lines of a whole file; throws [Problem] for anything that is not as it should be. */
    fun read(input: InputStream, passphrase: String, line: (String) -> Unit) {
        val data = DataInputStream(input)
        val header = ByteArray(HEADER)
        try {
            data.readFully(header)
        } catch (_: EOFException) {
            throw Problem(Problem.Kind.NOT_OURS)
        }
        if (!header.copyOfRange(0, 4).contentEquals(MAGIC)) throw Problem(Problem.Kind.NOT_OURS)
        if (header[4] != VERSION || header[5] != DERIVATION) throw Problem(Problem.Kind.TOO_NEW)
        val iterations = ByteBuffer.wrap(header, 6, 4).int
        if (iterations !in READABLE) throw Problem(Problem.Kind.CANNOT_OPEN)
        val key = SecretKeySpec(key(passphrase, header.copyOfRange(10, 26), iterations), "AES")
        var piece = 0L
        var total = HEADER.toLong()
        var rest = ByteArray(0)
        var length = readLength(data) ?: throw Problem(Problem.Kind.DAMAGED)
        while (true) {
            if (length !in TAG..PIECE + TAG) throw Problem(Problem.Kind.DAMAGED)
            total += 4 + length
            if (total > LARGEST + 4096) throw Problem(Problem.Kind.TOO_LARGE)
            val sealed = ByteArray(length)
            try {
                data.readFully(sealed)
            } catch (_: EOFException) {
                throw Problem(Problem.Kind.DAMAGED)
            }
            val next = readLength(data)
            val last = next == null
            val plain = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce(piece++)))
                cipher.updateAAD(header + byteArrayOf(if (last) 1 else 0))
                cipher.doFinal(sealed)
            } catch (_: GeneralSecurityException) {
                throw Problem(if (piece == 1L) Problem.Kind.CANNOT_OPEN else Problem.Kind.DAMAGED)
            }
            rest += plain
            var start = 0
            for (i in rest.indices) if (rest[i] == '\n'.code.toByte()) {
                line(String(rest, start, i - start, Charsets.UTF_8))
                start = i + 1
            }
            rest = rest.copyOfRange(start, rest.size)
            if (rest.size > 16 shl 20) throw Problem(Problem.Kind.DAMAGED)
            if (last) break
            length = next!!
        }
        if (rest.isNotEmpty()) throw Problem(Problem.Kind.DAMAGED)
    }

    /** Null: the end of the file. */
    private fun readLength(data: DataInputStream): Int? {
        val first = data.read()
        if (first < 0) return null
        val bytes = ByteArray(3)
        try {
            data.readFully(bytes)
        } catch (_: EOFException) {
            throw Problem(Problem.Kind.DAMAGED)
        }
        return (first shl 24) or ((bytes[0].toInt() and 0xff) shl 16) or ((bytes[1].toInt() and 0xff) shl 8) or (bytes[2].toInt() and 0xff)
    }
}
