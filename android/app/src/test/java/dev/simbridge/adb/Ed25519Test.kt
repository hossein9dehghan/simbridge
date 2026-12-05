package dev.simbridge.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.EdECPoint
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.EdECPublicKeySpec
import java.security.spec.NamedParameterSpec
import java.util.Random

class Ed25519Test {
    private fun big(n: Long) = BigInteger.valueOf(n)
    private fun pow2(n: Int) = BigInteger.ONE.shiftLeft(n)

    /** RFC 8032 5.1.5: the public key of a secret key. */
    private fun publicKeyOf(secret: ByteArray): ByteArray {
        val h = MessageDigest.getInstance("SHA-512").digest(secret).copyOf(32)
        h[0] = (h[0].toInt() and 0xf8).toByte()
        h[31] = (h[31].toInt() and 0x7f or 0x40).toByte()
        return EdPoint.BASE.times(fromLittleEndian(h)).encode()
    }

    // Independent: RFC 8032 section 7.1.
    private val rfc8032 = listOf(
        "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60" to
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
        "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb" to
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
        "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7" to
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
        "f5e5767cf153319517630f226876b86c8160cc583bc013744c6bf255f5cc0ee5" to
            "278117fc144c72340f67d0f2316e8386ceffbf2b2428c9c51fef7c597f1d426e",
    )

    @Test fun scalarMultiplicationMatchesRfc8032() {
        for ((secret, public) in rfc8032) assertEquals(public, publicKeyOf(hex(secret)).toHex())
    }

    @Test fun decodeEncodeRoundTripsRfc8032Keys() {
        for ((_, public) in rfc8032) assertEquals(public, EdPoint.decode(hex(public))!!.encode().toHex())
    }

    /** Independent: the JDK's Ed25519 accepts our public key for a signature it made itself. */
    @Test fun publicKeysAgreeWithTheJdk() {
        val random = Random(1)
        val factory = KeyFactory.getInstance("Ed25519", "SunEC")
        repeat(20) {
            val secret = ByteArray(32).also(random::nextBytes)
            val message = ByteArray(40).also(random::nextBytes)
            val private = factory.generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, secret))
            val signature = Signature.getInstance("Ed25519", "SunEC").run { initSign(private); update(message); sign() }

            val encoded = publicKeyOf(secret)
            val xOdd = encoded[31].toInt() and 0x80 != 0
            encoded[31] = (encoded[31].toInt() and 0x7f).toByte()
            val public = factory.generatePublic(
                EdECPublicKeySpec(NamedParameterSpec.ED25519, EdECPoint(xOdd, fromLittleEndian(encoded))),
            )
            assertTrue(Signature.getInstance("Ed25519", "SunEC").run { initVerify(public); update(message); verify(signature) })
        }
    }

    /** Independent: RFC 8032 5.1 gives B's coordinates and L. */
    @Test fun basePointAndOrderMatchRfc8032() {
        val x = BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
        val y = BigInteger("46316835694926478169428394003475163141307993866256225615783033603165251855960")
        assertEquals(EdPoint.fromAffine(x, y), EdPoint.BASE)
        assertEquals(EdPoint.IDENTITY, EdPoint.BASE.times(EdPoint.L))
        assertFalse(EdPoint.BASE.times(EdPoint.L - BigInteger.ONE) == EdPoint.IDENTITY)
    }

    /** Independent: BoringSSL's 15-entry tables for N and M, which need scalars up to 2^193. */
    @Test fun multiplesOfNAndMMatchBoringSslTables() {
        var entries = 0
        for (line in resourceLines("boringssl_spake2_tables.txt")) {
            val (name, index, x, y) = line.split(' ')
            val i = index.toInt()
            val k = (0..3).filter { i shr it and 1 == 1 }.fold(BigInteger.ZERO) { a, bit -> a + pow2(64 * bit) }
            val point = if (name == "N") Spake2.N else Spake2.M
            val expected = EdPoint.fromAffine(fromLittleEndian(hex(x)), fromLittleEndian(hex(y)))
            assertEquals("$name table entry $i", expected, point.times(k))
            entries++
        }
        assertEquals(30, entries)
    }

    /** Self-consistency: group laws. */
    @Test fun groupLaws() {
        val b = EdPoint.BASE
        assertEquals(b + b, b.times(big(2)))
        assertEquals(b.times(big(5)), b.times(big(2)) + b.times(big(3)))
        assertEquals(b, b.times(big(7)) - b.times(big(6)))
        assertEquals(EdPoint.IDENTITY, b - b)
        assertEquals(b, b + EdPoint.IDENTITY)
        assertEquals(EdPoint.IDENTITY, b.times(BigInteger.ZERO))
        val k = pow2(256) - BigInteger.ONE
        assertEquals(b.times(k.mod(EdPoint.L)), b.times(k))
    }

    /** The formulas have to be right for small-order points too, and scalars must not be reduced mod L. */
    @Test fun smallOrderPoints() {
        val order2 = EdPoint.fromAffine(BigInteger.ZERO, EdPoint.P - BigInteger.ONE)
        assertEquals(EdPoint.IDENTITY, order2 + order2)
        assertEquals(order2, order2.times(EdPoint.L)) // L is odd; reducing it would give the identity
        val order4 = EdPoint.decode(ByteArray(32))!! // y = 0
        assertEquals(order2, order4 + order4)
        val mixed = EdPoint.BASE + order4
        assertEquals(order4.times(EdPoint.L), mixed.times(EdPoint.L))
        assertEquals(EdPoint.IDENTITY, mixed.times(EdPoint.L.shiftLeft(2)))
    }

    @Test fun decodeRejectsWhatRfc8032Rejects() {
        assertNull("wrong length", EdPoint.decode(ByteArray(31)))
        assertNull("y = p", EdPoint.decode(toLittleEndian(EdPoint.P, 32)))
        val minusZero = toLittleEndian(BigInteger.ONE, 32).also { it[31] = 0x80.toByte() }
        assertNull("x = 0 with the sign bit", EdPoint.decode(minusZero))
        // About half of all y have no x: the JDK-independent count only has to be plausible.
        val onCurve = (0L until 200).count { EdPoint.decode(toLittleEndian(big(it), 32)) != null }
        assertTrue("$onCurve", onCurve in 70..130)
    }

    @Test fun littleEndianConversions() {
        assertArrayEquals(byteArrayOf(0xff.toByte(), 0, 0), toLittleEndian(big(255), 3))
        assertArrayEquals(byteArrayOf(0, 1), toLittleEndian(big(256), 2))
        assertEquals(big(0x80), fromLittleEndian(byteArrayOf(0x80.toByte())))
        assertNotNull(runCatching { toLittleEndian(big(256), 1) }.exceptionOrNull())
    }
}
