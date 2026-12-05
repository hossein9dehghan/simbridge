package dev.simbridge.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 over edwards25519, wire-compatible with BoringSSL's `SPAKE2_*` (crypto/curve25519/
 * spake25519.cc), which adbd uses for Wireless debugging pairing. This is a Kotlin re-implementation
 * written while reading that file (Apache-2.0, Copyright 2016 The BoringSSL Authors), not a
 * clean-room one; see android/NOTICE.
 *
 *   x  = 8 · (random mod ℓ)                       (cofactor-cleared ephemeral scalar)
 *   w  = (SHA-512(password) mod ℓ) + {ℓ, 2ℓ, 4ℓ}  (BoringSSL's fix: makes w ≡ 0 mod 8)
 *   msg = x·B + w·(M for alice, N for bob)
 *   K  = x · (their_msg − w·(N for alice, M for bob))
 *   key = SHA-512(len‖alice_name, len‖bob_name, len‖alice_msg, len‖bob_msg, len‖K, len‖SHA-512(pw))
 *
 * where `len‖v` is v prefixed with its length as 8 little-endian bytes.
 */
internal class Spake2(
    private val role: Role,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Role { ALICE, BOB }

    private var privateKey: BigInteger? = null
    private var passwordScalar: BigInteger? = null
    private var passwordHash: ByteArray? = null
    private var myMsg: ByteArray? = null

    /** Returns our 32-byte message. Call once. */
    fun generateMessage(password: ByteArray): ByteArray {
        check(myMsg == null) { "message already generated" }
        val seed = ByteArray(64).also(random::nextBytes)
        val x = fromLittleEndian(seed).mod(EdPoint.L).shiftLeft(3)

        val hash = sha512(password)
        var w = fromLittleEndian(hash).mod(EdPoint.L)
        var multiple = EdPoint.L
        for (bit in 0..2) {
            if (w.testBit(bit)) w += multiple
            multiple = multiple.shiftLeft(1)
        }
        check(w.mod(EIGHT).signum() == 0)

        val mask = (if (role == Role.ALICE) M else N).times(w)
        val msg = (EdPoint.BASE.times(x) + mask).encode()
        privateKey = x
        passwordScalar = w
        passwordHash = hash
        myMsg = msg
        return msg.copyOf()
    }

    /** Returns the 64-byte shared key, or null if their message is not a curve point. */
    fun processMessage(theirMsg: ByteArray): ByteArray? {
        val x = checkNotNull(privateKey) { "generateMessage first" }
        val msg = myMsg!!
        if (theirMsg.size != 32) return null
        val qStar = EdPoint.decode(theirMsg) ?: return null
        val peersMask = (if (role == Role.ALICE) N else M).times(passwordScalar!!)
        val shared = (qStar - peersMask).times(x).encode()

        val sha = MessageDigest.getInstance("SHA-512")
        fun update(v: ByteArray) {
            val len = ByteArray(8)
            var l = v.size.toLong()
            for (i in 0 until 8) { len[i] = (l and 0xff).toByte(); l = l ushr 8 }
            sha.update(len)
            sha.update(v)
        }
        if (role == Role.ALICE) {
            update(myName); update(theirName); update(msg); update(theirMsg)
        } else {
            update(theirName); update(myName); update(theirMsg); update(msg)
        }
        update(shared)
        update(passwordHash!!)
        privateKey = null
        return sha.digest()
    }

    companion object {
        private val EIGHT = BigInteger.valueOf(8)

        /**
         * BoringSSL's fixed points, found by hashing "edwards25519 point generation seed (M|N)"
         * with SHA-256 until the digest decodes as a point (checked in Spake2Test).
         */
        val M: EdPoint = EdPoint.decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        val N: EdPoint = EdPoint.decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!

        fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)
    }
}
