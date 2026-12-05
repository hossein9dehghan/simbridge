package dev.simbridge.protocol.link

import dev.simbridge.protocol.link.LinkException.Reason

/** GATT fragment header bits: `FIRST 0x80 | LAST 0x40 | seq (6 bits)`. */
internal object FragmentHeader {
    const val FIRST = 0x80
    const val LAST = 0x40
    const val SEQ_MASK = 0x3f

    /** Header byte plus the 4-byte total length. */
    const val FIRST_SIZE = 5

    /** Header byte alone. */
    const val NEXT_SIZE = 1
}

/** Smallest fragment size: the ATT value size of the default 23-byte MTU. */
const val MIN_FRAGMENT_LIMIT = 20

/** The largest value one GATT attribute may hold. */
const val MAX_FRAGMENT_LIMIT = 512

/** Splits messages into GATT fragments for one direction of one connection. Not thread-safe. */
class Fragmenter(firstSeq: Int = 0) {
    init {
        require(firstSeq in 0..FragmentHeader.SEQ_MASK)
    }

    private var seq = firstSeq

    /** The fragments of [message], each at most [limit] bytes including its header. */
    fun split(message: ByteArray, limit: Int): List<ByteArray> {
        require(limit >= MIN_FRAGMENT_LIMIT) { "fragment limit below $MIN_FRAGMENT_LIMIT" }
        require(message.isNotEmpty()) { "empty message" }
        val fragments = ArrayList<ByteArray>()
        var offset = 0
        while (offset < message.size) {
            val first = offset == 0
            val headerSize = if (first) FragmentHeader.FIRST_SIZE else FragmentHeader.NEXT_SIZE
            val count = minOf(limit - headerSize, message.size - offset)
            val fragment = ByteArray(headerSize + count)
            var header = seq
            if (first) {
                header = header or FragmentHeader.FIRST
                for (i in 0 until 4) fragment[1 + i] = (message.size ushr (24 - 8 * i)).toByte()
            }
            if (offset + count == message.size) header = header or FragmentHeader.LAST
            fragment[0] = header.toByte()
            System.arraycopy(message, offset, fragment, headerSize, count)
            fragments.add(fragment)
            offset += count
            seq = (seq + 1) and FragmentHeader.SEQ_MASK
        }
        return fragments
    }
}

/**
 * Reassembles GATT fragments of one direction of one connection. The first violation is final.
 * Memory grows with the bytes that actually arrived, never with the declared length. Not thread-safe.
 *
 * @param maxMessage the limit in force; read once per message, when its first fragment arrives.
 */
class Reassembler(firstSeq: Int = 0, private val maxMessage: () -> Int) {
    private var seq = firstSeq
    private var total = 0
    private var buffer: ByteArray? = null
    private var filled = 0
    private var failed = false

    /** Consumes one fragment; returns the message it completes, or null. */
    fun add(fragment: ByteArray): ByteArray? {
        if (failed) throw LinkException(Reason.CLOSED)
        try {
            return accept(fragment)
        } catch (e: LinkException) {
            failed = true
            buffer = null
            throw e
        }
    }

    private fun accept(fragment: ByteArray): ByteArray? {
        if (fragment.isEmpty()) throw LinkException(Reason.FRAGMENT_TOO_SHORT)
        val header = fragment[0].toInt() and 0xff
        val first = header and FragmentHeader.FIRST != 0
        val last = header and FragmentHeader.LAST != 0
        if (header and FragmentHeader.SEQ_MASK != seq) throw LinkException(Reason.FRAGMENT_BAD_SEQ)

        if (first) {
            if (buffer != null) throw LinkException(Reason.FRAGMENT_UNEXPECTED_FIRST)
            if (fragment.size < FragmentHeader.FIRST_SIZE) throw LinkException(Reason.FRAGMENT_TOO_SHORT)
            var declared = 0L
            for (i in 1..4) declared = (declared shl 8) or (fragment[i].toLong() and 0xff)
            if (declared == 0L) throw LinkException(Reason.EMPTY_MESSAGE)
            if (declared > maxMessage()) throw LinkException(Reason.MESSAGE_TOO_LARGE)
            total = declared.toInt()
        } else if (buffer == null) {
            throw LinkException(Reason.FRAGMENT_MISSING_FIRST)
        }

        val offset = if (first) FragmentHeader.FIRST_SIZE else FragmentHeader.NEXT_SIZE
        val count = fragment.size - offset
        if (count == 0) throw LinkException(Reason.FRAGMENT_EMPTY)
        if (count > total - filled) throw LinkException(Reason.FRAGMENT_OVERRUN)
        val complete = filled + count == total
        if (last && !complete) throw LinkException(Reason.FRAGMENT_EARLY_LAST)
        if (!last && complete) throw LinkException(Reason.FRAGMENT_MISSING_LAST)

        val target = room(filled + count)
        System.arraycopy(fragment, offset, target, filled, count)
        filled += count
        seq = (seq + 1) and FragmentHeader.SEQ_MASK
        if (!complete) return null
        val message = if (target.size == total) target else target.copyOf(total)
        buffer = null
        filled = 0
        return message
    }

    private fun room(needed: Int): ByteArray {
        val current = buffer
        if (current != null && current.size >= needed) return current
        val size = minOf(total.toLong(), maxOf(needed.toLong(), 2L * (current?.size ?: 512))).toInt()
        return (current?.copyOf(size) ?: ByteArray(size)).also { buffer = it }
    }
}
