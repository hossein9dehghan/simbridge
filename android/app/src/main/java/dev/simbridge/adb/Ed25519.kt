package dev.simbridge.adb

import java.math.BigInteger

/**
 * The edwards25519 group (-x² + y² = 1 + d·x²·y² over GF(2²⁵⁵ − 19)), just what SPAKE2 needs:
 * add, subtract, scalar multiply, and the standard 32-byte point encoding (RFC 8032 §5.1.2–3).
 *
 * Plain BigInteger arithmetic in extended coordinates. The addition formula used is complete
 * for this curve, so it is also used for doubling and is correct for points with a small-order
 * component (BoringSSL's SPAKE2 M and N points may have one). BigInteger is not constant-time;
 * that is acceptable for a one-off pairing.
 */
internal class EdPoint private constructor(
    private val x: BigInteger,
    private val y: BigInteger,
    private val z: BigInteger,
    private val t: BigInteger,
) {
    operator fun plus(o: EdPoint): EdPoint {
        val a = (y - x) * (o.y - o.x) % P
        val b = (y + x) * (o.y + o.x) % P
        val c = t * D2 % P * o.t % P
        val d = z * TWO * o.z % P
        val e = b - a
        val f = d - c
        val g = d + c
        val h = b + a
        return EdPoint(e * f % P, g * h % P, f * g % P, e * h % P)
    }

    operator fun unaryMinus() = EdPoint(P - x, y, z, P - t)

    operator fun minus(o: EdPoint) = this + (-o)

    /**
     * k·this for any non-negative k (not reduced mod the group order: SPAKE2 relies on the
     * exact multiple when the point has a small-order component). Fixed 256 iterations that
     * always add and double, so the loop shape does not depend on the scalar's bits.
     */
    fun times(k: BigInteger): EdPoint {
        require(k.signum() >= 0 && k.bitLength() <= 256)
        var r0 = IDENTITY
        var r1 = this
        for (i in 255 downTo 0) {
            if (k.testBit(i)) {
                r0 += r1; r1 += r1
            } else {
                r1 += r0; r0 += r0
            }
        }
        return r0
    }

    fun encode(): ByteArray {
        val zInv = z.mod(P).modInverse(P)
        val ax = (x * zInv).mod(P)
        val ay = (y * zInv).mod(P)
        val out = toLittleEndian(ay, 32)
        if (ax.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (other !is EdPoint) return false
        return (x * other.z - other.x * z).mod(P).signum() == 0 &&
            (y * other.z - other.y * z).mod(P).signum() == 0
    }

    override fun hashCode() = encode().contentHashCode()

    companion object {
        val P: BigInteger = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)

        /** Order of the prime-order subgroup: 2²⁵² + 27742317777372353535851937790883648493. */
        val L: BigInteger = BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")

        private val TWO = BigInteger.valueOf(2)
        private val D: BigInteger = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val D2 = D * TWO % P
        private val SQRT_M1: BigInteger = TWO.modPow((P - BigInteger.ONE).shiftRight(2), P)

        val IDENTITY = EdPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        /** The standard base point B (y = 4/5, x even). */
        val BASE: EdPoint = decode(
            hex("5866666666666666666666666666666666666666666666666666666666666666"),
        )!!

        fun fromAffine(x: BigInteger, y: BigInteger) = EdPoint(x.mod(P), y.mod(P), BigInteger.ONE, (x * y).mod(P))

        /** RFC 8032 point decoding; null when the bytes are not a point on the curve. */
        fun decode(bytes: ByteArray): EdPoint? {
            if (bytes.size != 32) return null
            val raw = bytes.copyOf()
            val sign = (raw[31].toInt() shr 7) and 1
            raw[31] = (raw[31].toInt() and 0x7f).toByte()
            val y = fromLittleEndian(raw)
            if (y >= P) return null

            val y2 = y * y % P
            val u = (y2 - BigInteger.ONE).mod(P)
            val v = (D * y2 + BigInteger.ONE) % P
            val v3 = v * v % P * v % P
            val v7 = v3 * v3 % P * v % P
            var x = u * v3 % P * (u * v7 % P).modPow((P - BigInteger.valueOf(5)).shiftRight(3), P) % P
            val vx2 = v * x % P * x % P
            x = when {
                vx2 == u -> x
                vx2 == (P - u) % P -> x * SQRT_M1 % P
                else -> return null
            }
            if (x.signum() == 0 && sign == 1) return null
            if (x.testBit(0) != (sign == 1)) x = P - x
            return fromAffine(x, y)
        }
    }
}

/** Little-endian unsigned integer, as used by every Ed25519 encoding. */
internal fun fromLittleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

internal fun toLittleEndian(n: BigInteger, size: Int): ByteArray {
    require(n.signum() >= 0 && n.bitLength() <= size * 8) { "value does not fit in $size bytes" }
    val be = n.toByteArray() // big-endian, maybe with a leading zero sign byte
    val out = ByteArray(size)
    for (i in 0 until minOf(size, be.size)) out[i] = be[be.size - 1 - i]
    return out
}

internal fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
