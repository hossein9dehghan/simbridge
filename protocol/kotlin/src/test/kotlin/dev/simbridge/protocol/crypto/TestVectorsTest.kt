package dev.simbridge.protocol.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Deterministic handshake vectors per crypto.md "Test vectors". Every derived value is cross-checked
 * against BouncyCastle, then the whole set is written to `test-vectors/handshake-v1.kotlin.json`
 * (path from the `simbridge.vectorsOut` system property set by build.gradle.kts).
 */
class TestVectorsTest {
    private object Inputs {
        val sI = "4cc7b0331a3f2d0ab6a9c42c330f66c3290c05a9543cc0fbdaa9c2fa6ed18276".hex()
        val sR = "83e194d25242e383b2dad1522f61bb4d01506740a3e12bb032f35d2e7c8cd2df".hex()
        val eI = "8224199911f394c999099165d9f53224d6126ba1479d8e434ec06368753d5cc4".hex()
        val eR = "48b1257f0feeb503ec692c50558b9453007fdb137f7e11900f48af58950ce690".hex()
        val nonceI = "3248af49253a6ad52e87d4e7a50ffc79ca570e2fccb15266c7bc772ff588ff73".hex()
        val nonceR = "247d7b73197c8ccb3e0c7ad1e20cb432480c293d18a41a91089730a9b39fdc34".hex()
        val pairingSecret = "325d729bc09e269a1387fbaa16f304b8".hex()
    }

    private class RecordSpec(val channel: Channel, val dir: Direction, val counter: Long, val plaintext: ByteArray)

    private val records = listOf(
        RecordSpec(Channel.CONTROL, Direction.I2R, 0, "hello from iPhone".toByteArray(Charsets.UTF_8)),
        RecordSpec(Channel.CONTROL, Direction.I2R, 1, "سلام".toByteArray(Charsets.UTF_8)),
        RecordSpec(Channel.CONTROL, Direction.R2I, 0, "hello from Android".toByteArray(Charsets.UTF_8)),
        RecordSpec(Channel.AUDIO, Direction.R2I, 0, ByteArray(40) { it.toByte() }),
    )

    @Test
    fun `inputs are the SHA-256 of their labels`() {
        val label = { s: String -> sha256(s.toByteArray(Charsets.US_ASCII)) }
        assertArrayEquals(label("simbridge-test-s_I"), Inputs.sI)
        assertArrayEquals(label("simbridge-test-s_R"), Inputs.sR)
        assertArrayEquals(label("simbridge-test-e_I"), Inputs.eI)
        assertArrayEquals(label("simbridge-test-e_R"), Inputs.eR)
        assertArrayEquals(label("simbridge-test-nonce_I"), Inputs.nonceI)
        assertArrayEquals(label("simbridge-test-nonce_R"), Inputs.nonceR)
        assertArrayEquals(label("simbridge-test-pairing").copyOf(16), Inputs.pairingSecret)
    }

    @Test
    fun `write handshake vectors`() {
        val pair = modeVectors(HandshakeMode.PAIR)
        val resume = modeVectors(HandshakeMode.RESUME)
        // Deterministic: a second run yields the same bytes.
        assertEquals(Json.encode(pair), Json.encode(modeVectors(HandshakeMode.PAIR)))
        assertEquals(Json.encode(resume), Json.encode(modeVectors(HandshakeMode.RESUME)))

        val doc = linkedMapOf(
            "version" to 1,
            "inputs" to linkedMapOf(
                "s_I" to Inputs.sI.hex(),
                "s_R" to Inputs.sR.hex(),
                "e_I" to Inputs.eI.hex(),
                "e_R" to Inputs.eR.hex(),
                "nonce_I" to Inputs.nonceI.hex(),
                "nonce_R" to Inputs.nonceR.hex(),
                "pairing_secret" to Inputs.pairingSecret.hex(),
            ),
            "modes" to linkedMapOf("pair" to pair, "resume" to resume),
        )
        val out = File(System.getProperty("simbridge.vectorsOut") ?: "../test-vectors/handshake-v1.kotlin.json")
        out.absoluteFile.parentFile.mkdirs()
        out.writeText(Json.encode(doc) + "\n")
    }

    private fun modeVectors(mode: HandshakeMode): Map<String, Any> {
        val sIKey = fixedKey(Inputs.sI)
        val sRKey = fixedKey(Inputs.sR)
        val eIKey = fixedKey(Inputs.eI)
        val eRKey = fixedKey(Inputs.eR)
        val pubSI = Bc.publicKey(Inputs.sI)
        val pubSR = Bc.publicKey(Inputs.sR)
        val pubEI = Bc.publicKey(Inputs.eI)
        val pubER = Bc.publicKey(Inputs.eR)
        assertArrayEquals(pubSI, sIKey.publicKey)
        assertArrayEquals(pubSR, sRKey.publicKey)

        val secret = if (mode == HandshakeMode.PAIR) Inputs.pairingSecret else null
        val initiator = Initiator(sIKey, pubSR, mode, secret, ephemeral = eIKey, nonce = Inputs.nonceI)
        val pairing = when (mode) {
            HandshakeMode.PAIR -> FakePairing(secret = Inputs.pairingSecret)
            HandshakeMode.RESUME -> FakePairing(paired = listOf(pubSI))
        }
        val responder = Responder(sRKey, pairing, ephemeral = eRKey, nonce = Inputs.nonceR)

        val clientHello = initiator.clientHello()
        val flight = responder.readClientHello(clientHello)
        initiator.readServerHello(flight.serverHello)
        val finished = initiator.readServerFinished(flight.serverFinished)
        val iSession = finished.session
        val rSession = responder.readClientFinished(finished.clientFinished)

        // Message layout, built independently.
        val modeByte = if (mode == HandshakeMode.PAIR) 0x01 else 0x02
        assertArrayEquals(byteArrayOf(0x01, 0x01, modeByte.toByte()) + pubEI + pubSI + Inputs.nonceI, clientHello)
        assertArrayEquals(byteArrayOf(0x02, 0x01) + pubER + Inputs.nonceR, flight.serverHello)

        // Key schedule, independently with BouncyCastle.
        val th = sha256("SimBridge-v1 handshake".toByteArray(Charsets.US_ASCII) + clientHello + flight.serverHello + pubSR)
        val dh1 = Bc.ecdh(Inputs.eI, pubER)
        val dh2 = Bc.ecdh(Inputs.eI, pubSR)
        val dh3 = Bc.ecdh(Inputs.sI, pubER)
        assertArrayEquals(dh1, Bc.ecdh(Inputs.eR, pubEI))
        assertArrayEquals(dh2, Bc.ecdh(Inputs.sR, pubEI))
        assertArrayEquals(dh3, Bc.ecdh(Inputs.eR, pubSI))
        val ikm = dh1 + dh2 + dh3 + (secret ?: ByteArray(0))
        val prk = bcHmac(th, ikm)
        val fkR = bcExpand(prk, "SimBridge-v1 finished R", 32)
        val fkI = bcExpand(prk, "SimBridge-v1 finished I", 32)
        val sessionId = bcExpand(prk, "SimBridge-v1 session id", 16)
        val keys = linkedMapOf<Pair<Channel, Direction>, ByteArray>()
        for (channel in Channel.entries) for (dir in Direction.entries) {
            keys[channel to dir] = bcExpand(prk, "SimBridge-v1 ${channel.label} ${dir.label}", 32)
        }

        // Same values from the code under test.
        val ks = KeySchedule(
            th = KeySchedule.transcriptHash(clientHello, flight.serverHello, pubSR),
            dh1 = eIKey.agree(pubER),
            dh2 = eIKey.agree(pubSR),
            dh3 = sIKey.agree(pubER),
            pairingSecret = secret,
        )
        assertArrayEquals(th, ks.th)
        assertArrayEquals(dh1, ks.dh1)
        assertArrayEquals(dh2, ks.dh2)
        assertArrayEquals(dh3, ks.dh3)
        assertArrayEquals(prk, ks.prk)
        assertArrayEquals(fkR, ks.fkR)
        assertArrayEquals(fkI, ks.fkI)
        assertArrayEquals(sessionId, ks.sessionId)
        for ((cd, key) in keys) assertArrayEquals(key, ks.key(cd.first, cd.second))
        assertArrayEquals(byteArrayOf(0x03) + bcHmac(fkR, th), flight.serverFinished)
        assertArrayEquals(byteArrayOf(0x04) + bcHmac(fkI, th), finished.clientFinished)
        assertArrayEquals(sessionId, iSession.sessionId)
        assertArrayEquals(sessionId, rSession.sessionId)

        // Records, sealed by the sessions in table order, checked against BouncyCastle GCM.
        val recordJson = records.map { spec ->
            val (sender, receiver) = if (spec.dir == Direction.I2R) iSession to rSession else rSession to iSession
            val record = sender.sealer(spec.channel).seal(spec.plaintext)
            val header = ByteArray(9).also { h ->
                h[0] = spec.channel.recordType
                for (i in 0 until 8) h[1 + i] = (spec.counter ushr (56 - 8 * i)).toByte()
            }
            assertArrayEquals(header + bcGcmSeal(keys.getValue(spec.channel to spec.dir), spec.counter, header, spec.plaintext), record)
            assertArrayEquals(spec.plaintext, receiver.opener(spec.channel).open(record))
            linkedMapOf(
                "channel" to spec.channel.label,
                "dir" to spec.dir.label,
                "type" to (spec.channel.recordType.toInt() and 0xff),
                "counter" to spec.counter,
                "plaintext_hex" to spec.plaintext.hex(),
                "record_hex" to record.hex(),
            )
        }

        return linkedMapOf(
            "S_I" to pubSI.hex(),
            "S_R" to pubSR.hex(),
            "E_I" to pubEI.hex(),
            "E_R" to pubER.hex(),
            "client_hello" to clientHello.hex(),
            "server_hello" to flight.serverHello.hex(),
            "th" to th.hex(),
            "dh1" to dh1.hex(),
            "dh2" to dh2.hex(),
            "dh3" to dh3.hex(),
            "prk" to prk.hex(),
            "fk_R" to fkR.hex(),
            "fk_I" to fkI.hex(),
            "server_finished" to flight.serverFinished.hex(),
            "client_finished" to finished.clientFinished.hex(),
            "session_id" to sessionId.hex(),
            "key_control_i2r" to keys.getValue(Channel.CONTROL to Direction.I2R).hex(),
            "key_control_r2i" to keys.getValue(Channel.CONTROL to Direction.R2I).hex(),
            "key_audio_i2r" to keys.getValue(Channel.AUDIO to Direction.I2R).hex(),
            "key_audio_r2i" to keys.getValue(Channel.AUDIO to Direction.R2I).hex(),
            "records" to recordJson,
        )
    }

    private fun bcHmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(key))
        mac.update(data, 0, data.size)
        return ByteArray(32).also { mac.doFinal(it, 0) }
    }

    private fun bcExpand(prk: ByteArray, info: String, length: Int): ByteArray {
        val gen = HKDFBytesGenerator(SHA256Digest())
        gen.init(HKDFParameters.skipExtractParameters(prk, info.toByteArray(Charsets.US_ASCII)))
        return ByteArray(length).also { gen.generateBytes(it, 0, length) }
    }

    private fun bcGcmSeal(key: ByteArray, counter: Long, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(12).also { n -> for (i in 0 until 8) n[4 + i] = (counter ushr (56 - 8 * i)).toByte() }
        val gcm = GCMBlockCipher.newInstance(AESEngine.newInstance())
        gcm.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(gcm.getOutputSize(plaintext.size))
        val n = gcm.processBytes(plaintext, 0, plaintext.size, out, 0)
        gcm.doFinal(out, n)
        return out
    }
}

/** Minimal JSON encoder for the vector file (maps keep insertion order; 2-space indent). */
private object Json {
    fun encode(value: Any?, indent: String = ""): String = when (value) {
        null -> "null"
        is String -> quote(value)
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> if (value.isEmpty()) "{}" else value.entries.joinToString(",\n", "{\n", "\n$indent}") { (k, v) ->
            "$indent  ${quote(k as String)}: ${encode(v, "$indent  ")}"
        }
        is List<*> -> if (value.isEmpty()) "[]" else value.joinToString(",\n", "[\n", "\n$indent]") {
            "$indent  ${encode(it, "$indent  ")}"
        }
        else -> error("unsupported JSON value: ${value::class}")
    }

    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}
