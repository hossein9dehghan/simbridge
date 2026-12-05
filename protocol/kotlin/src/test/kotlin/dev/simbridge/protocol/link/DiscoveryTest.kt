package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.crypto.hex
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.KeyParameter
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiscoveryTest {
    private val id = ByteArray(16) { it.toByte() }
    private val nonce = "a0a1a2a3a4a5a6a7".hex()
    private val key = SoftwareKeyAgreement.generate().publicKey
    private val secret = ByteArray(16) { (0xF0 + it).toByte() }

    @Test
    fun `mdns tag matches BouncyCastle HMAC`() {
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(id))
        val data = "SimBridge-v1 mdns".toByteArray(Charsets.US_ASCII) + nonce
        mac.update(data, 0, data.size)
        val expected = ByteArray(32).also { mac.doFinal(it, 0) }.copyOf(8)
        assertArrayEquals(expected, MdnsTag.compute(id, nonce))
    }

    @Test
    fun `txt record matches only its device`() {
        val txt = MdnsTag.txt(id, nonce)
        assertEquals(setOf("v", "n", "t"), txt.keys)
        assertEquals("1", txt["v"])
        assertFalse(txt.values.any { '=' in it || '+' in it || '/' in it })
        assertTrue(MdnsTag.matches(id, txt))
        assertFalse(MdnsTag.matches(ByteArray(16), txt))
        assertFalse(MdnsTag.matches(id, txt + ("v" to "2")))
        assertFalse(MdnsTag.matches(id, txt - "n"))
        assertFalse(MdnsTag.matches(id, txt - "t"))
        assertFalse(MdnsTag.matches(id, txt + ("t" to "AAAAAAAAAAA")))
        assertFalse(MdnsTag.matches(id, txt + ("t" to "")))
        assertFalse(MdnsTag.matches(id, txt + ("n" to "!!!")))
    }

    @Test
    fun `registrations are unlinkable`() {
        val a = MdnsRegistration.create(id)
        val b = MdnsRegistration.create(id)
        assertTrue(Regex("[0-9a-f]{16}").matches(a.instanceName))
        assertNotEquals(a.instanceName, b.instanceName)
        assertNotEquals(a.txt["n"], b.txt["n"])
        assertNotEquals(a.txt["t"], b.txt["t"])
        assertTrue(MdnsTag.matches(id, a.txt) && MdnsTag.matches(id, b.txt))
    }

    @Test
    fun `wrong sizes are refused`() {
        assertThrows(IllegalArgumentException::class.java) { MdnsTag.compute(ByteArray(15), nonce) }
        assertThrows(IllegalArgumentException::class.java) { MdnsTag.compute(id, ByteArray(7)) }
    }

    @Test
    fun `pair url round trip`() {
        val url = PairUrl(key, id, secret, 1_800_000_000).build()
        assertTrue(url.startsWith("simbridge://pair?v=1&k="))
        assertFalse(url.substringAfter("?").contains("=="))
        val parsed = checkNotNull(PairUrl.parse(url))
        assertArrayEquals(key, parsed.responderStatic)
        assertArrayEquals(id, parsed.deviceId)
        assertArrayEquals(secret, parsed.pairingSecret)
        assertEquals(1_800_000_000, parsed.expiresAtUnixSeconds)
        assertFalse(parsed.isExpired(1_799_999_999))
        assertTrue(parsed.isExpired(1_800_000_000))
        assertEquals("PairUrl(redacted)", parsed.toString())
    }

    @Test
    fun `pair url parser is strict`() {
        val ok = PairUrl(key, id, secret, 1_800_000_000).build()
        for (unknown in listOf("future=1", "future=1&future=2", "future", "future=a=b", "=x", "", "V=1")) {
            assertNotNull(PairUrl.parse("$ok&$unknown"), unknown)
            assertNotNull(PairUrl.parse(ok.replace("?", "?$unknown&")), unknown)
        }
        val q = ok.substringAfter('?').split('&')
        assertNotNull(PairUrl.parse("simbridge://pair?" + q.reversed().joinToString("&")))
        for (i in q.indices) assertNull(PairUrl.parse("simbridge://pair?" + q.filterIndexed { j, _ -> j != i }.joinToString("&")))
        for (p in q) assertNull(PairUrl.parse("$ok&$p"), "duplicate")
        for (name in listOf("v", "k", "id", "c", "e")) assertNull(PairUrl.parse("$ok&$name"), "duplicate without a value")
        val bad = listOf(
            "", "simbridge://pair", ok.replace("simbridge", "http"), ok.replace("://pair", "://pairs"), ok.replace("v=1", "v=2"),
            ok.replace("&e=1800000000", "&e=-5"), ok.replace("&e=1800000000", "&e=0"), ok.replace("&e=1800000000", "&e=1e9"),
            ok.replace("&e=1800000000", "&e=99999999999999999999999"), ok.replace("&e=1800000000", "&e="), ok.replace("&e=1800000000", "&e"),
            ok + "&pad=" + "x".repeat(2000), ok.replace("&id=", "&id=AA"), ok.replace("&c=", "&c=AA"), ok.replace("&k=", "&k=AA"),
            ok.replace(Regex("&id=[^&]*"), "&id=" + Base64Url.encode(id) + "=="),
            ok.replace(Regex("&c=[^&]*"), "&c=" + Base64Url.encode(secret.copyOf(8))),
            ok.replace(Regex("&k=[^&]*"), "&k=" + Base64Url.encode(key.copyOf().also { it[64] = (it[64] + 1).toByte() })),
        )
        for (b in bad) assertNull(PairUrl.parse(b), "accepted a malformed URL")
        // Stray trailing bits: same bytes, different text.
        val idText = Base64Url.encode(id)
        val stray = idText.dropLast(1) + if (idText.last() == 'w') 'x' else 'B'
        assertNull(PairUrl.parse(ok.replace("&id=$idText", "&id=$stray")))
    }
}
