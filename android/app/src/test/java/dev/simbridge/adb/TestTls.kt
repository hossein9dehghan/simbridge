package dev.simbridge.adb

import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Conscrypt, as on Android, so that a TLS exporter is available on the JVM. */
internal object TestTls {
    val conscrypt: Provider = Conscrypt.newProvider()

    /** Makes Conscrypt the default TLS provider, as it is on Android. */
    fun install() {
        if (Security.getProvider(conscrypt.name) == null) Security.insertProviderAt(conscrypt, 1)
    }

    fun export(socket: SSLSocket, label: String, length: Int): ByteArray? = Conscrypt.exportKeyingMaterial(socket, label, null, length)

    /** As on Android 12 and later. */
    val platform = PairingTls.platform(::export)

    /** As on Android 11. */
    val small = PairingTls.Opener { key, plain, _, _ -> SmallTls(key, plain) }

    /** A TLS 1.3 server context; [accept] decides about the client's certificate. */
    fun serverContext(accept: (X509Certificate) -> Boolean): SSLContext {
        val identity = AdbKey.generate()
        val private = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(identity.privateKeyPkcs8()))
        val password = "x".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("server", private, password, arrayOf<Certificate>(toSun(identity.certificate)))
        }
        val keyManagers = KeyManagerFactory.getInstance("PKIX").apply { init(store, password) }.keyManagers
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?) {
                if (!accept(chain[0])) throw CertificateException("unknown client key")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw UnsupportedOperationException()
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLSv1.3", conscrypt).apply { init(keyManagers, arrayOf(trust), null) }
    }

    private fun toSun(cert: X509Certificate) = java.security.cert.CertificateFactory.getInstance("X.509", "SUN")
        .generateCertificate(ByteArrayInputStream(cert.encoded)) as X509Certificate
}
