package dev.simbridge.protocol.crypto

import dev.simbridge.protocol.crypto.RecordException.Reason
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A logical channel. Each has its own keys and counters, and accepts exactly one record type. */
enum class Channel(internal val label: String, val recordType: Byte) {
    /** Protobuf `simbridge.v1.Envelope` records (type 0x10). */
    CONTROL("control", 0x10),

    /** Opus frame records (type 0x20). */
    AUDIO("audio", 0x20),
}

internal enum class Direction(val label: String) { I2R("i2r"), R2I("r2i") }

/** Record layout: `type (1) | counter (8) | ciphertext | tag (16)`. */
object Records {
    const val HEADER_SIZE = 9
    const val TAG_SIZE = 16
    const val OVERHEAD = HEADER_SIZE + TAG_SIZE

    /** Maximum length of a whole record (1 MiB). */
    const val MAX_SIZE = 1 shl 20
    const val MAX_PLAINTEXT_SIZE = MAX_SIZE - OVERHEAD
}

/** A record (or frame) that must close the connection. [reason] is for local logs and tests only. */
class RecordException(val reason: Reason) : Exception("record rejected: $reason") {
    /** Why the record was rejected. */
    enum class Reason {
        /** Too short or longer than [Records.MAX_SIZE]. */
        MALFORMED,
        /** Record type not allowed on this channel. */
        BAD_TYPE,
        /** Counter is not exactly the next expected value (replay, reorder, loss). */
        BAD_COUNTER,
        /** Authentication tag did not verify. */
        BAD_TAG,
        /** The 64-bit counter is used up; reconnect to re-key. */
        COUNTER_EXHAUSTED,
        /** This opener already rejected a record; the connection must be closed. */
        CLOSED,
    }
}

/**
 * Keys and counters of an established connection. [sealer] protects outgoing records and [opener]
 * checks incoming ones, per [Channel]. Both enforce strictly sequential counters, so records must be
 * transmitted in the order they were sealed and opened in the order they arrived.
 */
class Session internal constructor(role: Role, schedule: KeySchedule, val mode: HandshakeMode, peerStaticKey: ByteArray) {
    internal enum class Role { INITIATOR, RESPONDER }

    private val id = schedule.sessionId.copyOf()
    private val peerStatic = peerStaticKey.copyOf()
    private val sealers: Map<Channel, RecordSealer>
    private val openers: Map<Channel, RecordOpener>

    /** 16-byte identifier shared by both peers. */
    val sessionId: ByteArray
        get() = id.copyOf()

    /** The peer's static public key (`S_R` for the initiator, `S_I` for the responder). */
    val peerStaticKey: ByteArray
        get() = peerStatic.copyOf()

    init {
        val (outgoing, incoming) = when (role) {
            Role.INITIATOR -> Direction.I2R to Direction.R2I
            Role.RESPONDER -> Direction.R2I to Direction.I2R
        }
        sealers = Channel.entries.associateWith { RecordSealer(it, schedule.key(it, outgoing)) }
        openers = Channel.entries.associateWith { RecordOpener(it, schedule.key(it, incoming)) }
    }

    /** Seals outgoing records on [channel]. */
    fun sealer(channel: Channel): RecordSealer = sealers.getValue(channel)

    /** Opens incoming records on [channel]. */
    fun opener(channel: Channel): RecordOpener = openers.getValue(channel)
}

/** Encrypts records for one channel and direction. Counter starts at 0. */
class RecordSealer internal constructor(val channel: Channel, key: ByteArray, startCounter: Long = 0) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = startCounter // unsigned 64-bit
    private var exhausted = false

    /**
     * Returns the record for [plaintext] (at most [Records.MAX_PLAINTEXT_SIZE] bytes).
     * @throws RecordException with [Reason.COUNTER_EXHAUSTED] once the counter would wrap.
     */
    fun seal(plaintext: ByteArray): ByteArray = seal(channel.recordType, plaintext)

    @Synchronized
    internal fun seal(type: Byte, plaintext: ByteArray): ByteArray {
        require(plaintext.size <= Records.MAX_PLAINTEXT_SIZE) { "plaintext too large" }
        if (exhausted) throw RecordException(Reason.COUNTER_EXHAUSTED)
        val out = ByteArray(Records.OVERHEAD + plaintext.size)
        writeHeader(out, type, counter)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(Records.TAG_SIZE * 8, nonce(counter)))
        cipher.updateAAD(out, 0, Records.HEADER_SIZE)
        cipher.doFinal(plaintext, 0, plaintext.size, out, Records.HEADER_SIZE)
        if (counter == -1L) exhausted = true else counter++
        return out
    }
}

/** Decrypts and verifies records for one channel and direction. The first failure is final. */
class RecordOpener internal constructor(val channel: Channel, key: ByteArray, startCounter: Long = 0) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var expected = startCounter // unsigned 64-bit
    private var exhausted = false
    private var failed = false

    /**
     * Returns the plaintext of [record].
     * @throws RecordException if the record is malformed, has the wrong type or counter, or fails
     *   authentication; the connection must then be closed.
     */
    @Synchronized
    fun open(record: ByteArray): ByteArray {
        if (failed) throw RecordException(Reason.CLOSED)
        try {
            if (record.size < Records.OVERHEAD || record.size > Records.MAX_SIZE) throw RecordException(Reason.MALFORMED)
            if (record[0] != channel.recordType) throw RecordException(Reason.BAD_TYPE)
            val counter = readLong(record, 1)
            if (exhausted || counter != expected) throw RecordException(Reason.BAD_COUNTER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(Records.TAG_SIZE * 8, nonce(counter)))
            cipher.updateAAD(record, 0, Records.HEADER_SIZE)
            val plaintext = try {
                cipher.doFinal(record, Records.HEADER_SIZE, record.size - Records.HEADER_SIZE)
            } catch (_: AEADBadTagException) {
                throw RecordException(Reason.BAD_TAG)
            }
            if (expected == -1L) exhausted = true else expected++
            return plaintext
        } catch (e: Throwable) {
            failed = true
            throw e
        }
    }
}

private fun writeHeader(out: ByteArray, type: Byte, counter: Long) {
    out[0] = type
    writeLong(out, 1, counter)
}

/** `0x00000000 || counter`. */
private fun nonce(counter: Long): ByteArray = ByteArray(12).also { writeLong(it, 4, counter) }

private fun writeLong(out: ByteArray, offset: Int, value: Long) {
    for (i in 0 until 8) out[offset + i] = (value ushr (56 - 8 * i)).toByte()
}

private fun readLong(input: ByteArray, offset: Int): Long {
    var value = 0L
    for (i in 0 until 8) value = (value shl 8) or (input[offset + i].toLong() and 0xff)
    return value
}
