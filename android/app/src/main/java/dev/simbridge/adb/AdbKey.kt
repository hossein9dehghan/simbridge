package dev.simbridge.adb

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * Our identity towards adbd: an RSA-2048 key (what adb's pairing and TLS auth expect) and a
 * self-signed certificate for it. Plain JCA, so it runs in JVM tests; AdbKeyStore persists it.
 *
 * adbd needs the private key inside the TLS stack (client auth), so it is a software key. Anyone
 * holding it gets a shell on the phone while Wireless debugging is on, so it must never leave
 * the device.
 *
 * The public key format and TLS usage were written from AOSP adb / libcrypto_utils sources
 * (Apache-2.0); see android/NOTICE.
 */
internal class AdbKey private constructor(
    private val privateKey: PrivateKey,
    val publicKey: RSAPublicKey,
    val certificate: X509Certificate,
) {
    /** As adbd stores it, without the name. */
    val adbPublicKeyBase64: String get() = adbPublicKey("x").substringBefore(' ')

    /** The `adbkey.pub` line adbd stores: base64(android_pubkey) + " " + name. */
    fun adbPublicKey(name: String): String =
        Base64.getEncoder().encodeToString(encodeAndroidPubkey(publicKey)) + " " + name

    /** The private key as PKCS#8, only for storing it encrypted (AdbKeyStore). Never log this. */
    fun privateKeyPkcs8(): ByteArray = privateKey.encoded

    /**
     * A fresh TLS 1.3 context per connection (no session cache, so no resumption that would skip
     * client auth), presenting our certificate and accepting any server certificate. Accepting any
     * server is what adb itself does: for pairing, SPAKE2 is bound to the TLS session; for
     * connect, adbd authenticates us, and we only ever talk to our own device.
     */
    fun sslContext(): SSLContext = SSLContext.getInstance("TLSv1.3").apply {
        init(arrayOf(keyManager), arrayOf(TrustAnyServer), SecureRandom())
    }

    /** RSASSA-PSS with SHA-256, as TLS 1.3 wants it. */
    fun signPss(data: ByteArray): ByteArray = Signature.getInstance("SHA256withRSA/PSS").run {
        initSign(privateKey)
        update(data)
        sign()
    }

    private val keyManager = object : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(certificate) else null
        override fun getPrivateKey(alias: String?) = if (alias == ALIAS) privateKey else null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    @Suppress("CustomX509TrustManager")
    private object TrustAnyServer : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw UnsupportedOperationException()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = throw UnsupportedOperationException()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = throw UnsupportedOperationException()
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val ALIAS = "adb"
        private const val CERT_COMMON_NAME = "SimBridge adb"

        /** A new RSA-2048 key with its self-signed certificate. Blocking (RSA keygen takes ~0.5 s). */
        fun generate(): AdbKey {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val certDer = selfSignedCertificate(pair.public.encoded, CERT_COMMON_NAME, pair.private)
            return AdbKey(pair.private, pair.public as RSAPublicKey, parseCertificate(certDer))
        }

        /** Restores a key from [privateKeyPkcs8] output and the certificate it was created with. */
        fun fromEncoded(pkcs8: ByteArray, certDer: ByteArray): AdbKey {
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            val cert = parseCertificate(certDer)
            return AdbKey(privateKey, cert.publicKey as RSAPublicKey, cert)
        }

        private fun parseCertificate(der: ByteArray) = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }
}

/**
 * adb's binary public key format (libcrypto_utils android_pubkey_encode), all little-endian:
 * u32 words(=64), u32 n0inv (−1/n mod 2³²), n[256], rr[256] (2⁴⁰⁹⁶ mod n), u32 e.
 */
internal fun encodeAndroidPubkey(key: RSAPublicKey): ByteArray {
    val n = key.modulus
    require(n.bitLength() <= 2048) { "adb keys are RSA-2048" }
    val r32 = BigInteger.ONE.shiftLeft(32)
    val n0inv = r32 - n.mod(r32).modInverse(r32)
    val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
    val out = java.nio.ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    out.putInt(64)
    out.putInt(n0inv.toInt())
    out.put(toLittleEndian(n, 256))
    out.put(toLittleEndian(rr, 256))
    out.putInt(key.publicExponent.toInt())
    return out.array()
}

/** A minimal X.509 v3 self-signed certificate (SHA256withRSA, no extensions), DER-encoded. */
internal fun selfSignedCertificate(
    spki: ByteArray,
    commonName: String,
    signer: PrivateKey,
    nowMillis: Long = System.currentTimeMillis(),
): ByteArray {
    val sha256WithRsa = Der.seq(Der.oid("1.2.840.113549.1.1.11"), Der.NULL)
    val name = Der.seq(Der.set(Der.seq(Der.oid("2.5.4.3"), Der.utf8(commonName))))
    val day = 24L * 3600 * 1000
    val tbs = Der.seq(
        Der.explicit(0, Der.integer(BigInteger.valueOf(2))),
        Der.integer(BigInteger(63, SecureRandom()).add(BigInteger.ONE)),
        sha256WithRsa,
        name,
        Der.seq(Der.time(nowMillis - day), Der.time(nowMillis + 20 * 365 * day)),
        name,
        spki,
    )
    val sig = Signature.getInstance("SHA256withRSA").run {
        initSign(signer)
        update(tbs)
        sign()
    }
    return Der.seq(tbs, sha256WithRsa, Der.bitString(sig))
}

/** Just enough DER to write one certificate. */
internal object Der {
    val NULL = byteArrayOf(0x05, 0x00)

    fun tlv(tag: Int, body: ByteArray): ByteArray {
        val len = body.size
        val header = when {
            len < 0x80 -> byteArrayOf(tag.toByte(), len.toByte())
            len < 0x100 -> byteArrayOf(tag.toByte(), 0x81.toByte(), len.toByte())
            len < 0x10000 -> byteArrayOf(tag.toByte(), 0x82.toByte(), (len shr 8).toByte(), len.toByte())
            else -> error("DER value too long")
        }
        return header + body
    }

    fun seq(vararg items: ByteArray) = tlv(0x30, items.fold(ByteArray(0)) { a, b -> a + b })
    fun set(vararg items: ByteArray) = tlv(0x31, items.fold(ByteArray(0)) { a, b -> a + b })
    fun explicit(tag: Int, inner: ByteArray) = tlv(0xa0 or tag, inner)
    fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())
    fun utf8(s: String) = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    fun bitString(bits: ByteArray) = tlv(0x03, byteArrayOf(0) + bits)

    /** RFC 5280 4.1.2.5: UTCTime up to 2049, GeneralizedTime from 2050. */
    fun time(millis: Long): ByteArray {
        val date = java.util.Date(millis)
        fun format(pattern: String) = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(date)
        return if (format("yyyy").toInt() < 2050) {
            tlv(0x17, format("yyMMddHHmmss'Z'").toByteArray(Charsets.US_ASCII))
        } else {
            tlv(0x18, format("yyyyMMddHHmmss'Z'").toByteArray(Charsets.US_ASCII))
        }
    }

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val body = java.io.ByteArrayOutputStream()
        body.write((parts[0] * 40 + parts[1]).toInt())
        for (p in parts.drop(2)) {
            val chunks = ArrayList<Int>()
            var v = p
            do { chunks.add((v and 0x7f).toInt()); v = v ushr 7 } while (v != 0L)
            for (i in chunks.indices.reversed()) body.write(chunks[i] or if (i > 0) 0x80 else 0)
        }
        return tlv(0x06, body.toByteArray())
    }
}
