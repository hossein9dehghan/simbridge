package dev.simbridge.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

class Spake2Test {
    private val alice = "adb pair client\u0000".toByteArray()
    private val bob = "adb pair server\u0000".toByteArray()

    private fun pair(passwordA: String, passwordB: String): Pair<ByteArray?, ByteArray?> {
        val a = Spake2(Spake2.Role.ALICE, alice, bob)
        val b = Spake2(Spake2.Role.BOB, bob, alice)
        val msgA = a.generateMessage(passwordA.toByteArray())
        val msgB = b.generateMessage(passwordB.toByteArray())
        return a.processMessage(msgB) to b.processMessage(msgA)
    }

    /** Independent: the recipe in BoringSSL's source, and the published M and N encodings and coordinates. */
    @Test fun mAndNComeFromTheirSeeds() {
        fun fromSeed(seed: String): EdPoint {
            var digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
            while (true) {
                EdPoint.decode(digest)?.let { return it }
                digest = MessageDigest.getInstance("SHA-256").digest(digest)
            }
        }
        val m = fromSeed("edwards25519 point generation seed (M)")
        val n = fromSeed("edwards25519 point generation seed (N)")
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", m.encode().toHex())
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", n.encode().toHex())
        assertEquals(m, Spake2.M)
        assertEquals(n, Spake2.N)
        assertEquals(
            EdPoint.fromAffine(
                BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
                BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"),
            ),
            m,
        )
        assertEquals(
            EdPoint.fromAffine(
                BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
                BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"),
            ),
            n,
        )
    }

    /** Self-consistency. */
    @Test fun samePasswordGivesTheSameKey() {
        repeat(8) { // 8: each low-bits case of the password scalar is likely
            val (a, b) = pair("password $it", "password $it")
            assertEquals(64, a!!.size)
            assertArrayEquals(a, b)
        }
    }

    /** Self-consistency. */
    @Test fun wrongPasswordGivesDifferentKeys() {
        val (a, b) = pair("123456", "123457")
        assertNotNull(a)
        assertNotNull(b)
        assertFalse(a.contentEquals(b))
    }

    /** Self-consistency. */
    @Test fun keysAreFreshAndMessagesAreRandom() {
        val x = Spake2(Spake2.Role.ALICE, alice, bob).generateMessage("p".toByteArray())
        val y = Spake2(Spake2.Role.ALICE, alice, bob).generateMessage("p".toByteArray())
        assertFalse(x.contentEquals(y))
        assertFalse(pair("p", "p").first.contentEquals(pair("p", "p").first))
    }

    /** Self-consistency: the names are part of the key. */
    @Test fun namesAreBound() {
        val a = Spake2(Spake2.Role.ALICE, alice, bob)
        val b = Spake2(Spake2.Role.BOB, "someone else".toByteArray(), alice)
        val msgA = a.generateMessage("p".toByteArray())
        val msgB = b.generateMessage("p".toByteArray())
        assertFalse(a.processMessage(msgB).contentEquals(b.processMessage(msgA)))
    }

    @Test fun invalidMessagesAreRejected() {
        val a = Spake2(Spake2.Role.ALICE, alice, bob)
        a.generateMessage("p".toByteArray())
        assertNull(a.processMessage(ByteArray(31)))
        val offCurve = (0L..10).map { toLittleEndian(BigInteger.valueOf(it), 32) }.first { EdPoint.decode(it) == null }
        assertNull(a.processMessage(offCurve))
    }

    /**
     * Independent: a pairing recorded with the real `adb pair` (BoringSSL as alice). Rebuilding
     * bob from the recorded randomness has to give the key that opens what adb encrypted, which
     * covers M, N, the password scalar, the transcript, HKDF, the nonce and AES-GCM.
     */
    @Test fun recordedPairingWithRealAdb() {
        val t = resourceLines("adb_pairing_transcript.txt").associate { it.substringBefore(' ') to hex(it.substringAfter(' ')) }
        val spake = Spake2(Spake2.Role.BOB, bob, alice, FixedRandom(t.getValue("bob_random")))
        val password = t.getValue("password")
        assertArrayEquals(t.getValue("bob_msg"), spake.generateMessage(password))
        val key = spake.processMessage(t.getValue("alice_msg"))!!
        val peerInfo = PairingClient.PairingCipher(key).decrypt(t.getValue("alice_peer_info"))
        assertEquals(PairingClient.PEER_INFO_SIZE, peerInfo!!.size)
        assertEquals(0, peerInfo[0].toInt()) // ADB_RSA_PUB_KEY
        assertArrayEquals(t.getValue("alice_public_key"), peerInfo.copyOfRange(1, 1 + t.getValue("alice_public_key").size))

        val wrong = Spake2(Spake2.Role.BOB, bob, alice, FixedRandom(t.getValue("bob_random")))
        wrong.generateMessage(password.copyOf().also { it[0] = (it[0] + 1).toByte() })
        val wrongKey = wrong.processMessage(t.getValue("alice_msg"))!!
        assertNull(PairingClient.PairingCipher(wrongKey).decrypt(t.getValue("alice_peer_info")))
    }
}

/** Returns exactly [bytes], once. Tests only. */
internal class FixedRandom(private val bytes: ByteArray) : java.security.SecureRandom() {
    override fun nextBytes(out: ByteArray) {
        require(out.size == bytes.size)
        bytes.copyInto(out)
    }
}
