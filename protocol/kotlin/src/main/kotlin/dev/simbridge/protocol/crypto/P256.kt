package dev.simbridge.protocol.crypto

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.EllipticCurve

/**
 * NIST P-256 helpers: SEC1 uncompressed encoding (`0x04 || X || Y`, 65 bytes) and on-curve validation.
 *
 * Curve parameters are spelled out so the same code works with every JCA provider (SunEC, Conscrypt).
 */
object P256 {
    /** Length of a SEC1 uncompressed public key. */
    const val PUBLIC_KEY_SIZE = 65

    /** Length of an ECDH shared secret (the X coordinate). */
    const val SHARED_SECRET_SIZE = 32

    private const val COORDINATE_SIZE = 32

    private val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val A = BigInteger("ffffffff00000001000000000000000000000000fffffffffffffffffffffffc", 16)
    private val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    private val GX = BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16)
    private val GY = BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16)
    private val N = BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)

    /** P-256 domain parameters for `KeyFactory("EC")` specs. */
    val params: ECParameterSpec = ECParameterSpec(EllipticCurve(ECFieldFp(P), A, B), ECPoint(GX, GY), N, 1)

    /**
     * Parses and validates a SEC1 uncompressed public key.
     * @throws IllegalArgumentException if the encoding is wrong or the point is not on the curve.
     */
    fun decodePublicKey(sec1: ByteArray): ECPublicKey {
        val point = decodePoint(sec1)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
    }

    /** Encodes a P-256 public key as SEC1 uncompressed (65 bytes). */
    fun encodePublicKey(key: ECPublicKey): ByteArray {
        require(key.params.curve == params.curve) { "not a P-256 key" }
        val out = ByteArray(PUBLIC_KEY_SIZE)
        out[0] = 0x04
        writeCoordinate(key.w.affineX, out, 1)
        writeCoordinate(key.w.affineY, out, 1 + COORDINATE_SIZE)
        return out
    }

    /** True if [sec1] is a well-formed uncompressed encoding of a point on P-256. */
    fun isValidPublicKey(sec1: ByteArray): Boolean =
        try {
            decodePoint(sec1)
            true
        } catch (_: IllegalArgumentException) {
            false
        }

    private fun decodePoint(sec1: ByteArray): ECPoint {
        require(sec1.size == PUBLIC_KEY_SIZE && sec1[0] == 0x04.toByte()) { "not a SEC1 uncompressed P-256 key" }
        val x = BigInteger(1, sec1.copyOfRange(1, 1 + COORDINATE_SIZE))
        val y = BigInteger(1, sec1.copyOfRange(1 + COORDINATE_SIZE, PUBLIC_KEY_SIZE))
        require(x < P && y < P) { "coordinate out of range" }
        // y^2 = x^3 + ax + b (mod p). The cofactor is 1, so any curve point other than infinity
        // (which has no uncompressed encoding) is in the prime-order group.
        val lhs = y.multiply(y).mod(P)
        val rhs = x.multiply(x).add(A).multiply(x).add(B).mod(P)
        require(lhs == rhs) { "point not on P-256" }
        return ECPoint(x, y)
    }

    private fun writeCoordinate(value: BigInteger, out: ByteArray, offset: Int) {
        val bytes = value.toByteArray() // big-endian two's complement: may carry a leading 0x00
        val start = if (bytes.size > COORDINATE_SIZE) bytes.size - COORDINATE_SIZE else 0
        val length = bytes.size - start
        require(length <= COORDINATE_SIZE && (0 until start).all { bytes[it] == 0.toByte() }) { "coordinate too large" }
        System.arraycopy(bytes, start, out, offset + COORDINATE_SIZE - length, length)
    }
}
