package dev.simbridge.server

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Proves in both directions that the peer knows the token, without sending it:
 *
 *   app    → HELLO    { u8 min, u8 max, nonceA }
 *   server → HELLO_OK { u8 chosen, nonceS, HMAC(token, "server" …) }
 *   app    → PROOF    { HMAC(token, "app" …) }
 *   server → READY
 *
 * This comes on top of the kernel's word about the peer's UID, never instead of it. The server
 * speaks before the app proved anything, but only to a peer whose UID it already checked.
 */
internal object Handshake {
    private val random = SecureRandom()

    fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)

    fun serverProof(token: ByteArray, hello: ByteArray, chosen: Int, nonceS: ByteArray) =
        hmac(token, "simbridge server proof v1", hello, chosen, nonceS)

    fun appProof(token: ByteArray, hello: ByteArray, chosen: Int, nonceS: ByteArray) =
        hmac(token, "simbridge app proof v1", hello, chosen, nonceS)

    /** Every input has a fixed length except the label, which is unique per role. */
    private fun hmac(token: ByteArray, label: String, hello: ByteArray, chosen: Int, nonceS: ByteArray): ByteArray {
        require(token.size == Wire.TOKEN_BYTES)
        require(hello.size == 2 + Wire.NONCE_BYTES && nonceS.size == Wire.NONCE_BYTES)
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(token, "HmacSHA256"))
            update(label.toByteArray(Charsets.US_ASCII))
            update(0)
            update(hello)
            update(chosen.toByte())
            doFinal(nonceS)
        }
    }

    fun helloPayload(min: Int, max: Int, nonceA: ByteArray): ByteArray =
        ByteBuffer.allocate(2 + Wire.NONCE_BYTES).put(min.toByte()).put(max.toByte()).put(nonceA).array()

    /** The highest version both sides speak, or null. */
    fun choose(peerMin: Int, peerMax: Int, min: Int = Wire.PROTOCOL_MIN, max: Int = Wire.PROTOCOL_MAX): Int? {
        if (peerMin !in 1..peerMax) return null
        return minOf(peerMax, max).takeIf { it >= maxOf(peerMin, min) }
    }

    fun same(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
}
