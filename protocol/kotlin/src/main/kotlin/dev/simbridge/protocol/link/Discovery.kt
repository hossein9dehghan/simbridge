package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.P256
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object Base64Url {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(data: ByteArray): String = encoder.encodeToString(data)

    /** Strict decoding: no padding, no line breaks, no stray trailing bits. Null when malformed. */
    fun decode(text: String): ByteArray? {
        val data = try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return data.takeIf { encode(it) == text }
    }
}

/** mDNS discovery tag: lets a paired initiator recognise its phone without making registrations linkable. */
object MdnsTag {
    const val SERVICE_TYPE = "_simbridge._tcp"
    const val NONCE_SIZE = 8
    const val TAG_SIZE = 8
    const val DEVICE_ID_SIZE = 16
    private val LABEL = "SimBridge-v1 mdns".toByteArray(Charsets.US_ASCII)

    fun compute(deviceId: ByteArray, nonce: ByteArray): ByteArray {
        require(deviceId.size == DEVICE_ID_SIZE) { "device_id must be $DEVICE_ID_SIZE bytes" }
        require(nonce.size == NONCE_SIZE) { "nonce must be $NONCE_SIZE bytes" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(deviceId, "HmacSHA256"))
        mac.update(LABEL)
        return mac.doFinal(nonce).copyOf(TAG_SIZE)
    }

    /** TXT record for one registration. */
    fun txt(deviceId: ByteArray, nonce: ByteArray): Map<String, String> = linkedMapOf(
        "v" to "1",
        "n" to Base64Url.encode(nonce),
        "t" to Base64Url.encode(compute(deviceId, nonce)),
    )

    /** True if a TXT record was published by the device with [deviceId]. Only a filter, never authentication. */
    fun matches(deviceId: ByteArray, txt: Map<String, String>): Boolean {
        if (txt["v"] != "1") return false
        val nonce = txt["n"]?.let(Base64Url::decode)?.takeIf { it.size == NONCE_SIZE } ?: return false
        val tag = txt["t"]?.let(Base64Url::decode)?.takeIf { it.size == TAG_SIZE } ?: return false
        return MessageDigest.isEqual(tag, compute(deviceId, nonce))
    }
}

/** Everything published by one mDNS registration; create a new one for every registration. */
class MdnsRegistration private constructor(val instanceName: String, val txt: Map<String, String>) {
    companion object {
        fun create(deviceId: ByteArray, random: SecureRandom = SecureRandom()): MdnsRegistration {
            val name = ByteArray(8).also(random::nextBytes)
            val nonce = ByteArray(MdnsTag.NONCE_SIZE).also(random::nextBytes)
            return MdnsRegistration(name.joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 0xff) }, MdnsTag.txt(deviceId, nonce))
        }
    }
}

/** The pairing QR content. Holds the pairing secret: never log it or the URL. */
class PairUrl(responderStatic: ByteArray, deviceId: ByteArray, pairingSecret: ByteArray, val expiresAtUnixSeconds: Long) {
    private val s = responderStatic.copyOf()
    private val id = deviceId.copyOf()
    private val c = pairingSecret.copyOf()

    val responderStatic: ByteArray get() = s.copyOf()
    val deviceId: ByteArray get() = id.copyOf()
    val pairingSecret: ByteArray get() = c.copyOf()

    init {
        require(P256.isValidPublicKey(s)) { "invalid responder key" }
        require(id.size == MdnsTag.DEVICE_ID_SIZE) { "device_id must be ${MdnsTag.DEVICE_ID_SIZE} bytes" }
        require(c.size == PairingSecrets.SECRET_SIZE) { "pairing secret must be ${PairingSecrets.SECRET_SIZE} bytes" }
        require(expiresAtUnixSeconds > 0) { "invalid expiry" }
    }

    fun isExpired(nowUnixSeconds: Long): Boolean = nowUnixSeconds >= expiresAtUnixSeconds

    fun build(): String =
        "$PREFIX?v=1&k=${Base64Url.encode(s)}&id=${Base64Url.encode(id)}&c=${Base64Url.encode(c)}&e=$expiresAtUnixSeconds"

    override fun toString(): String = "PairUrl(redacted)"

    companion object {
        private const val PREFIX = "simbridge://pair"
        private const val MAX_LENGTH = 1024
        private val KNOWN = setOf("v", "k", "id", "c", "e")
        private val EXPIRY = Regex("[1-9][0-9]{0,17}")

        /**
         * Parses a QR string, or returns null if it is not a valid version 1 pairing URL. Parameters may come
         * in any order; repeated known ones are rejected and unknown ones ignored. Does not check the expiry.
         */
        fun parse(text: String): PairUrl? {
            if (text.length > MAX_LENGTH || !text.startsWith("$PREFIX?")) return null
            val params = HashMap<String, String>()
            for (part in text.substring(PREFIX.length + 1).split('&')) {
                val name = part.substringBefore('=')
                if (name in KNOWN && params.put(name, part.substringAfter('=', "")) != null) return null
            }
            if (params["v"] != "1") return null
            val k = params["k"]?.let(Base64Url::decode) ?: return null
            val id = params["id"]?.let(Base64Url::decode) ?: return null
            val c = params["c"]?.let(Base64Url::decode) ?: return null
            val e = params["e"]?.takeIf(EXPIRY::matches)?.toLong() ?: return null
            return try {
                PairUrl(k, id, c, e)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
