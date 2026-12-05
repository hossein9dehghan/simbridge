package dev.simbridge.protocol.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec

class P256Test {
    @Test
    fun `parameters match the platform's secp256r1`() {
        val platform = AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        assertEquals(platform.curve, P256.params.curve)
        assertEquals(platform.generator, P256.params.generator)
        assertEquals(platform.order, P256.params.order)
        assertEquals(platform.cofactor, P256.params.cofactor)
    }

    @Test
    fun `encode and decode round trip, matching BouncyCastle`() {
        repeat(20) {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val encoded = P256.encodePublicKey(pair.public as ECPublicKey)
            val scalar = (pair.private as ECPrivateKey).s
            assertArrayEquals(Bc.publicKey(toFixed32(scalar)), encoded)
            assertEquals((pair.public as ECPublicKey).w, P256.decodePublicKey(encoded).w)
        }
    }

    @Test
    fun `ECDH is symmetric and matches BouncyCastle`() {
        val aScalar = sha256("a".toByteArray())
        val bScalar = sha256("b".toByteArray())
        val a = fixedKey(aScalar)
        val b = fixedKey(bScalar)
        val ab = a.agree(b.publicKey)
        assertArrayEquals(ab, b.agree(a.publicKey))
        assertArrayEquals(Bc.ecdh(aScalar, b.publicKey), ab)
        assertEquals(32, ab.size)
    }

    @Test
    fun `rejects invalid encodings and off-curve points`() {
        val valid = SoftwareKeyAgreement.generate().publicKey
        assertTrue(P256.isValidPublicKey(valid))

        val p = P256.params.curve.field.let { (it as java.security.spec.ECFieldFp).p }
        val invalid = listOf(
            valid.copyOf(64),
            valid + 0.toByte(),
            valid.copyOf().also { it[0] = 0x02 },
            ByteArray(65).also { it[0] = 0x04 }, // (0, 0) is not on the curve
            valid.flip(64), // y changed: off the curve
            byteArrayOf(0x04) + toFixed32(p) + valid.copyOfRange(33, 65), // x = p, out of range
        )
        for (key in invalid) {
            assertFalse(P256.isValidPublicKey(key), key.hex())
            assertThrows(IllegalArgumentException::class.java) { P256.decodePublicKey(key) }
            assertThrows(IllegalArgumentException::class.java) { SoftwareKeyAgreement.generate().agree(key) }
        }
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size >= 32) bytes.copyOfRange(bytes.size - 32, bytes.size) else ByteArray(32 - bytes.size) + bytes
    }
}
