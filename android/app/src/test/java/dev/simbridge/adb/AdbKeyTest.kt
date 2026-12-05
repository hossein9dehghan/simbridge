package dev.simbridge.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

class AdbKeyTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Independent: `adb keygen` writes a private key and the public key line for it. */
    @Test fun publicKeyEncodingMatchesAdbKeygen() {
        val adb = adbBinary()
        assumeTrue("no adb binary", adb != null)
        repeat(3) { i ->
            val keyFile = tmp.root.resolve("throwaway$i")
            val process = ProcessBuilder(adb!!.path, "keygen", keyFile.path)
                .redirectErrorStream(true)
                // adb must not find the user's ~/.android.
                .apply { environment().keys.removeAll { it.startsWith("ADB_") || it.startsWith("ANDROID_") } }
                .apply { environment()["HOME"] = tmp.root.path }
                .start()
            val log = process.inputStream.readBytes().decodeToString()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS))
            assertEquals(log, 0, process.exitValue())

            val pem = keyFile.readText().lines().filter { !it.startsWith("-----") }.joinToString("")
            val rsa = KeyFactory.getInstance("RSA")
            val private = rsa.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem))) as RSAPrivateCrtKey
            val public = rsa.generatePublic(RSAPublicKeySpec(private.modulus, private.publicExponent)) as RSAPublicKey

            val expected = tmp.root.resolve("throwaway$i.pub").readText().trim().substringBefore(' ')
            assertEquals(expected, Base64.getEncoder().encodeToString(encodeAndroidPubkey(public)))
        }
    }

    /** Partly independent: the defining equations of the format, checked with plain arithmetic. */
    @Test fun publicKeyFieldsSatisfyTheirEquations() {
        val key = AdbKey.generate()
        val n = key.publicKey.modulus
        val buf = ByteBuffer.wrap(Base64.getDecoder().decode(key.adbPublicKey("a@b").substringBefore(' '))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(524, buf.remaining())
        assertEquals(64, buf.getInt())
        val n0inv = buf.getInt().toLong() and 0xffffffffL
        val r32 = BigInteger.ONE.shiftLeft(32)
        assertEquals(r32 - BigInteger.ONE, (n * BigInteger.valueOf(n0inv)).mod(r32))
        assertEquals(n, fromLittleEndian(ByteArray(256).also(buf::get)))
        assertEquals(BigInteger.TWO.pow(4096).mod(n), fromLittleEndian(ByteArray(256).also(buf::get)))
        assertEquals(65537, buf.getInt())
        assertTrue(key.adbPublicKey("a@b").endsWith(" a@b"))
    }

    /** Independent parsers: the JDK's, and Conscrypt's (BoringSSL), which is what Android uses. */
    @Test fun certificateParsesAndVerifies() {
        val key = AdbKey.generate()
        val der = key.certificate.encoded
        for (factory in listOf(
            CertificateFactory.getInstance("X.509", "SUN"),
            CertificateFactory.getInstance("X.509", TestTls.conscrypt),
        )) {
            val cert = factory.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            assertEquals(3, cert.version)
            assertEquals("SHA256withRSA", cert.sigAlgName.replace("SHA256WithRSA", "SHA256withRSA"))
            assertTrue(cert.serialNumber.signum() > 0)
            assertEquals(cert.subjectX500Principal, cert.issuerX500Principal)
            assertEquals("CN=SimBridge adb", cert.subjectX500Principal.name)
            cert.checkValidity()
            cert.verify(cert.publicKey)
            assertEquals(key.publicKey, KeyFactory.getInstance("RSA", "SunRsaSign").translateKey(cert.publicKey))
        }
    }

    /** RFC 5280: UTCTime through 2049, GeneralizedTime from 2050; the parsers are independent. */
    @Test fun certificateValidityAcrossYear2050() {
        val generator = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val day = 24L * 3600 * 1000
        for (instant in listOf("2026-11-23T00:00:00Z", "2035-01-01T00:00:00Z", "2049-12-31T23:59:59Z", "2051-06-01T00:00:00Z")) {
            val now = java.time.Instant.parse(instant).toEpochMilli()
            val der = selfSignedCertificate(generator.public.encoded, "t", generator.private, now)
            for (factory in listOf(
                CertificateFactory.getInstance("X.509", "SUN"),
                CertificateFactory.getInstance("X.509", TestTls.conscrypt),
            )) {
                val cert = factory.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                assertEquals(now - day, cert.notBefore.time)
                assertEquals(now + 20 * 365 * day, cert.notAfter.time)
            }
        }
    }

    /** Independent: the openssl command line accepts and verifies the certificate. */
    @Test fun certificateIsAcceptedByOpenssl() {
        val file = tmp.newFile("cert.der").apply { writeBytes(AdbKey.generate().certificate.encoded) }
        val pem = tmp.root.resolve("cert.pem")
        assumeTrue("no openssl", java.io.File("/usr/bin/openssl").canExecute())
        fun openssl(vararg args: String): Pair<Int, String> {
            val p = ProcessBuilder(listOf("/usr/bin/openssl") + args).redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().decodeToString()
            assertTrue(p.waitFor(30, TimeUnit.SECONDS))
            return p.exitValue() to out
        }
        val (parse, parseLog) = openssl("x509", "-inform", "DER", "-in", file.path, "-out", pem.path)
        assertEquals(parseLog, 0, parse)
        val (verify, verifyLog) = openssl("verify", "-check_ss_sig", "-CAfile", pem.path, pem.path)
        assertEquals(verifyLog, 0, verify)
    }

    @Test fun derLengthsAndOids() {
        assertEquals("0500", Der.NULL.toHex())
        assertEquals("06092a864886f70d01010b", Der.oid("1.2.840.113549.1.1.11").toHex()) // RFC 8017
        assertEquals("0603550403", Der.oid("2.5.4.3").toHex())
        assertEquals("020200ff", Der.integer(BigInteger.valueOf(255)).toHex())
        assertArrayEquals(hex("047f0000"), Der.tlv(4, ByteArray(127)).copyOf(4))
        assertArrayEquals(hex("04818000"), Der.tlv(4, ByteArray(128)).copyOf(4))
        assertArrayEquals(hex("04820100"), Der.tlv(4, ByteArray(256)).copyOf(4))
    }

    /** Self-consistency: storing and restoring keeps the identity. */
    @Test fun restoredKeyIsTheSame() {
        val key = AdbKey.generate()
        val again = AdbKey.fromEncoded(key.privateKeyPkcs8(), key.certificate.encoded)
        assertEquals(key.adbPublicKey("x"), again.adbPublicKey("x"))
        assertArrayEquals(key.privateKeyPkcs8(), again.privateKeyPkcs8())
    }

    /** Independent: RFC 5869 test case 3 (no salt, no info). */
    @Test fun hkdfMatchesRfc5869() {
        val okm = PairingClient.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0), 32)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d", okm.toHex())
    }
}
