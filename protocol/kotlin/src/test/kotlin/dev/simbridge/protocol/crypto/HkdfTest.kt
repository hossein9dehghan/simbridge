package dev.simbridge.protocol.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Random

class HkdfTest {
    @Test
    fun `RFC 5869 test case 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = "000102030405060708090a0b0c".hex()
        val info = "f0f1f2f3f4f5f6f7f8f9".hex()

        val prk = Hkdf.extract(salt, ikm)
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", prk.hex())
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            Hkdf.expand(prk, info, 42).hex(),
        )
    }

    @Test
    fun `RFC 5869 test case 3 - empty salt and info`() {
        val prk = Hkdf.extract(ByteArray(0), ByteArray(22) { 0x0b })
        assertEquals("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04", prk.hex())
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            Hkdf.expand(prk, ByteArray(0), 42).hex(),
        )
    }

    @Test
    fun `matches BouncyCastle for assorted lengths`() {
        val random = Random(1)
        for (length in listOf(0, 1, 16, 32, 33, 64, 100, 255 * 32)) {
            val salt = ByteArray(32).also(random::nextBytes)
            val ikm = ByteArray(96).also(random::nextBytes)
            val info = ByteArray(23).also(random::nextBytes)
            val expected = ByteArray(length)
            HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(ikm, salt, info)) }.generateBytes(expected, 0, length)
            assertEquals(expected.hex(), Hkdf.expand(Hkdf.extract(salt, ikm), info, length).hex(), "length $length")
        }
    }
}
