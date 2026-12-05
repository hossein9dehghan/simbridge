package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Bc
import dev.simbridge.protocol.crypto.hex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/** Writes `test-vectors/transport-v1.kotlin.json` (see transport.md "Test vectors"). */
class TransportVectorsTest {
    @Test
    fun `write transport vectors`() {
        val cases = listOf(1, 15, 16, 165, 600).flatMap { n -> listOf(20, 182, 512).map { Triple(n, it, 0) } } + Triple(165, 20, 62)
        val fragmentation = cases.joinToString(",\n") { (length, limit, firstSeq) ->
            val message = ByteArray(length) { it.toByte() }
            val fragments = Fragmenter(firstSeq).split(message, limit)
            val r = Reassembler(firstSeq) { 1024 }
            assertArrayEquals(message, fragments.map { r.add(it) }.last())
            val list = fragments.joinToString(",\n") { "        \"${it.hex()}\"" }
            "    {\n      \"length\": $length,\n      \"limit\": $limit,\n      \"first_seq\": $firstSeq,\n      \"fragments\": [\n$list\n      ]\n    }"
        }
        val deviceId = "000102030405060708090a0b0c0d0e0f".hex()
        val nonce = "a0a1a2a3a4a5a6a7".hex()
        val txt = MdnsTag.txt(deviceId, nonce)
        val sR = Bc.publicKey("83e194d25242e383b2dad1522f61bb4d01506740a3e12bb032f35d2e7c8cd2df".hex())
        val url = PairUrl(sR, deviceId, "325d729bc09e269a1387fbaa16f304b8".hex(), 1_800_000_000).build()
        assertEquals(url, checkNotNull(PairUrl.parse(url)).build())
        val json = """{
  "version": 1,
  "fragmentation": [
$fragmentation
  ],
  "mdns": {
    "device_id": "${deviceId.hex()}",
    "nonce": "${nonce.hex()}",
    "tag": "${MdnsTag.compute(deviceId, nonce).hex()}",
    "n": "${txt["n"]}",
    "t": "${txt["t"]}"
  },
  "pair_url": "$url"
}
"""
        File(System.getProperty("simbridge.transportVectorsOut") ?: "../test-vectors/transport-v1.kotlin.json").writeText(json)
    }
}
