package dev.simbridge.ui

/**
 * A QR code (ISO/IEC 18004, model 2): byte mode, error correction level M, versions 1 to 12, which is far more than the
 * pairing URL needs. Our own code, so that the app has no library that sees the pairing secret. Free of Android types.
 */
internal class QrCode private constructor(val version: Int, private val modules: Array<BooleanArray>) {
    /** Modules per side, without the quiet zone. */
    val size: Int = modules.size

    /** True for a dark module. */
    operator fun get(x: Int, y: Int): Boolean = modules[y][x]

    override fun toString() = "QrCode(redacted)"

    companion object {
        /** Light modules that must surround the code. */
        const val QUIET_ZONE = 4

        /** [mask] 0 to 7; null picks the one with the lowest penalty. */
        fun encode(data: ByteArray, mask: Int? = null): QrCode {
            require(mask == null || mask in 0..7) { "mask" }
            val version = (1..MAX_VERSION).firstOrNull { data.size <= capacity(it) } ?: throw IllegalArgumentException("too long")
            val drawing = Drawing(version, interleave(version, codewords(version, data)))
            val candidates = if (mask != null) listOf(drawing.masked(mask)) else (0..7).map(drawing::masked)
            return QrCode(version, candidates.minBy(::penalty))
        }

        /** Bytes of data that fit. */
        private fun capacity(version: Int) = (dataCodewords(version) * 8 - 4 - countBits(version)) / 8

        private fun countBits(version: Int) = if (version < 10) 8 else 16

        private fun dataCodewords(version: Int) = BLOCKS[version - 1].run { count1 * data1 + count2 * (data1 + 1) }

        private fun codewords(version: Int, data: ByteArray): ByteArray {
            val bits = Bits(dataCodewords(version))
            bits.add(0b0100, 4) // byte mode
            bits.add(data.size, countBits(version))
            data.forEach { bits.add(it.toInt() and 0xff, 8) }
            bits.finish()
            return bits.bytes
        }

        /** Splits the data into blocks, adds error correction and interleaves everything. */
        private fun interleave(version: Int, data: ByteArray): ByteArray {
            val b = BLOCKS[version - 1]
            var at = 0
            val blocks = List(b.count1 + b.count2) { i ->
                val length = if (i < b.count1) b.data1 else b.data1 + 1
                data.copyOfRange(at, at + length).also { at += length }
            }
            val corrections = blocks.map { ReedSolomon.remainder(it, b.correction) }
            val out = ArrayList<Byte>()
            for (i in 0..b.data1) blocks.forEach { if (i < it.size) out += it[i] }
            for (i in 0 until b.correction) corrections.forEach { out += it[i] }
            return out.toByteArray()
        }

        internal fun penalty(m: Array<BooleanArray>): Int {
            val n = m.size
            var sum = 0
            val line = BooleanArray(n)
            for (i in 0 until n) {
                for (j in 0 until n) line[j] = m[i][j]
                sum += linePenalty(line)
                for (j in 0 until n) line[j] = m[j][i]
                sum += linePenalty(line)
            }
            for (y in 0 until n - 1) for (x in 0 until n - 1) {
                if (m[y][x] == m[y][x + 1] && m[y][x] == m[y + 1][x] && m[y][x] == m[y + 1][x + 1]) sum += 3
            }
            val dark = m.sumOf { row -> row.count { it } }
            val total = n * n
            return sum + kotlin.math.abs(dark * 20 - total * 10) / total * 10
        }

        /** Runs of five or more, and patterns that look like a finder. */
        internal fun linePenalty(line: BooleanArray): Int {
            var sum = 0
            var run = 0
            for (i in line.indices) {
                run = if (i > 0 && line[i] == line[i - 1]) run + 1 else 1
                if (run == 5) sum += 3 else if (run > 5) sum++
            }
            for (start in 0..line.size - FINDER_LIKE.size) {
                if (FINDER_LIKE.indices.all { line[start + it] == FINDER_LIKE[it] }) sum += 40
                if (FINDER_LIKE.indices.all { line[start + it] == FINDER_LIKE[FINDER_LIKE.size - 1 - it] }) sum += 40
            }
            return sum
        }

        private val FINDER_LIKE = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)

        private const val MAX_VERSION = 12

        /** [count1] blocks of [data1] and [count2] of [data1] + 1 codewords, each with [correction] more. */
        private class Blocks(val correction: Int, val count1: Int, val data1: Int, val count2: Int = 0)

        /** Level M, by version. */
        private val BLOCKS = listOf(
            Blocks(10, 1, 16),
            Blocks(16, 1, 28),
            Blocks(26, 1, 44),
            Blocks(18, 2, 32),
            Blocks(24, 2, 43),
            Blocks(16, 4, 27),
            Blocks(18, 4, 31),
            Blocks(22, 2, 38, 2),
            Blocks(22, 3, 36, 2),
            Blocks(26, 4, 43, 1),
            Blocks(30, 1, 50, 4),
            Blocks(22, 6, 36, 2),
        )

        /** Centres of the alignment patterns, by version. */
        private val ALIGNMENT = listOf(
            intArrayOf(),
            intArrayOf(6, 18),
            intArrayOf(6, 22),
            intArrayOf(6, 26),
            intArrayOf(6, 30),
            intArrayOf(6, 34),
            intArrayOf(6, 22, 38),
            intArrayOf(6, 24, 42),
            intArrayOf(6, 26, 46),
            intArrayOf(6, 28, 50),
            intArrayOf(6, 30, 54),
            intArrayOf(6, 32, 58),
        )
    }

    private class Bits(size: Int) {
        val bytes = ByteArray(size)
        private var length = 0

        fun add(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if ((value shr i) and 1 != 0) bytes[length / 8] = (bytes[length / 8].toInt() or (0x80 shr (length % 8))).toByte()
                length++
            }
        }

        /** Terminator and padding. */
        fun finish() {
            length = minOf(length + 4, bytes.size * 8)
            length = (length + 7) / 8 * 8
            var pad = 0xec
            for (i in length / 8 until bytes.size) {
                bytes[i] = pad.toByte()
                pad = pad xor (0xec xor 0x11)
            }
        }
    }

    private object ReedSolomon {
        private val exp = IntArray(512)
        private val log = IntArray(256)

        init {
            var x = 1
            for (i in 0 until 255) {
                exp[i] = x
                log[x] = i
                x = x shl 1
                if (x > 255) x = x xor 0x11d
            }
            for (i in 255 until 512) exp[i] = exp[i - 255]
        }

        private fun times(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

        fun remainder(data: ByteArray, degree: Int): ByteArray {
            // Coefficients of the generator without the leading 1, highest first.
            var generator = intArrayOf()
            for (i in 0 until degree) {
                val full = intArrayOf(1) + generator
                val next = IntArray(full.size)
                for (j in full.indices) next[j] = times(full[j], exp[i]) xor (if (j + 1 < full.size) full[j + 1] else 0)
                generator = next
            }
            val result = IntArray(degree)
            for (byte in data) {
                val factor = (byte.toInt() and 0xff) xor result[0]
                for (j in 0 until degree) result[j] = (if (j + 1 < degree) result[j + 1] else 0) xor times(generator[j], factor)
            }
            return ByteArray(degree) { result[it].toByte() }
        }
    }

    private class Drawing(private val version: Int, data: ByteArray) {
        private val n = version * 4 + 17
        private val dark = Array(n) { BooleanArray(n) }

        /** Modules that are not data: not masked. */
        private val fixed = Array(n) { BooleanArray(n) }

        init {
            for (i in 0 until n) {
                set(6, i, i % 2 == 0)
                set(i, 6, i % 2 == 0)
            }
            finder(3, 3)
            finder(n - 4, 3)
            finder(3, n - 4)
            val centres = ALIGNMENT[version - 1]
            for (x in centres) for (y in centres) {
                val onFinder = (x == 6 && y == 6) || (x == 6 && y == n - 7) || (x == n - 7 && y == 6)
                if (!onFinder) alignment(x, y)
            }
            format(0) // reserves the place
            versionInfo()
            place(data)
        }

        private fun set(x: Int, y: Int, value: Boolean) {
            dark[y][x] = value
            fixed[y][x] = true
        }

        private fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until n && y in 0 until n) set(x, y, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)).let { it != 2 && it != 4 })
            }
        }

        private fun alignment(cx: Int, cy: Int) {
            for (dy in -2..2) for (dx in -2..2) set(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
        }

        /** Level M (bits 00) and the mask, twice. */
        private fun format(mask: Int) {
            var rest = mask
            repeat(10) { rest = (rest shl 1) xor ((rest shr 9) * 0x537) }
            val bits = ((mask shl 10) or rest) xor 0x5412
            fun bit(i: Int) = (bits shr i) and 1 != 0
            for (i in 0..5) set(8, i, bit(i))
            set(8, 7, bit(6))
            set(8, 8, bit(7))
            set(7, 8, bit(8))
            for (i in 9..14) set(14 - i, 8, bit(i))
            for (i in 0..7) set(n - 1 - i, 8, bit(i))
            for (i in 8..14) set(8, n - 15 + i, bit(i))
            set(8, n - 8, true)
        }

        private fun versionInfo() {
            if (version < 7) return
            var rest = version
            repeat(12) { rest = (rest shl 1) xor ((rest shr 11) * 0x1f25) }
            val bits = (version shl 12) or rest
            for (i in 0 until 18) {
                val value = (bits shr i) and 1 != 0
                set(n - 11 + i % 3, i / 3, value)
                set(i / 3, n - 11 + i % 3, value)
            }
        }

        /** Two columns at a time, from the right, alternately up and down. */
        private fun place(data: ByteArray) {
            var i = 0
            var right = n - 1
            var up = true
            while (right > 0) {
                if (right == 6) right-- // the timing column
                for (step in 0 until n) {
                    val y = if (up) n - 1 - step else step
                    for (x in intArrayOf(right, right - 1)) {
                        if (fixed[y][x]) continue
                        if (i < data.size * 8) dark[y][x] = (data[i / 8].toInt() shr (7 - i % 8)) and 1 != 0
                        i++
                    }
                }
                up = !up
                right -= 2
            }
        }

        fun masked(mask: Int): Array<BooleanArray> {
            format(mask)
            return Array(n) { y -> BooleanArray(n) { x -> dark[y][x] != (!fixed[y][x] && masks(mask, x, y)) } }
        }

        private fun masks(mask: Int, x: Int, y: Int): Boolean = when (mask) {
            0 -> (x + y) % 2 == 0
            1 -> y % 2 == 0
            2 -> x % 3 == 0
            3 -> (x + y) % 3 == 0
            4 -> (x / 3 + y / 2) % 2 == 0
            5 -> x * y % 2 + x * y % 3 == 0
            6 -> (x * y % 2 + x * y % 3) % 2 == 0
            else -> ((x + y) % 2 + x * y % 3) % 2 == 0
        }
    }
}
