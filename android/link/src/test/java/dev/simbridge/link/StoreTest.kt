package dev.simbridge.link

import dev.simbridge.link.ble.BleUuids
import dev.simbridge.link.key.Seal
import dev.simbridge.link.key.WrappedKeyProvider
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.Identity
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.store.StaticKeyProvider
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import org.junit.Assert.assertNull

class StoreTest {
    private val dir = tempDir()
    private val file = File(dir, "sub/paired")
    private fun key() = SoftwareKeyAgreement.generate().publicKey

    @Test
    fun `paired keys survive a restart and can be removed`() {
        val a = key()
        val b = key()
        val store = PairedKeyFile(file) { 42 }
        assertFalse(store.isPaired(a))
        store.add(a)
        store.add(b)
        val again = PairedKeyFile(file)
        assertTrue(again.isPaired(a) && again.isPaired(b))
        assertFalse(again.isPaired(key()))
        assertEquals(2, again.list().size)
        assertArrayEquals(a, again.list()[0].staticKey)
        assertEquals(42L, again.list()[0].pairedAtMs)
        assertEquals("PairedPhone(redacted)", again.list()[0].toString())
        again.remove(a)
        assertFalse(again.isPaired(a))
        assertFalse(PairedKeyFile(file).isPaired(a))
        assertTrue(PairedKeyFile(file).isPaired(b))
        again.clear()
        assertTrue(PairedKeyFile(file).list().isEmpty())
    }

    @Test
    fun `a damaged file means nobody is paired`() {
        val a = key()
        PairedKeyFile(file).add(a)
        val good = file.readText()
        for (bad in listOf("", "x", good.replace("paired-1", "paired-9"), good + "junk\n", good.dropLast(40), good.replace(" ", " x"), good + "AAAA 5\n")) {
            file.writeText(bad)
            assertTrue(PairedKeyFile(file).list().isEmpty())
        }
        file.writeText(good)
        assertTrue(PairedKeyFile(file).isPaired(a))
    }

    @Test
    fun `add fails loudly and does not pair when it cannot be stored`() {
        file.mkdirs()
        File(file, "x").createNewFile()
        val store = PairedKeyFile(file)
        val a = key()
        assertThrows(IOException::class.java) { store.add(a) }
        assertFalse(store.isPaired(a))
    }

    @Test
    fun `remove takes effect even if the disk fails`() {
        val a = key()
        val store = PairedKeyFile(file)
        store.add(a)
        file.delete()
        file.mkdirs()
        File(file, "x").createNewFile()
        assertThrows(IOException::class.java) { store.remove(a) }
        assertFalse(store.isPaired(a))
    }

    @Test
    fun `invalid keys are refused`() {
        assertThrows(IllegalArgumentException::class.java) { PairedKeyFile(file).add(ByteArray(65)) }
    }

    private class Keys(var stored: StaticKeyAgreement? = null) : StaticKeyProvider {
        var created = 0
        var failure: Exception? = null
        override fun load(): StaticKeyAgreement? = failure?.let { throw it } ?: stored
        override fun create(): StaticKeyAgreement = SoftwareKeyAgreement.generate().also { stored = it; created++ }
    }

    private val identityFile = File(dir, "identity")

    @Test
    fun `identity is created once and stable`() {
        val keys = Keys()
        val paired = PairedKeyFile(file)
        val first = Identity.load(identityFile, keys, paired)
        assertEquals(16, first.deviceId.size)
        paired.add(key())
        val second = Identity.load(identityFile, keys, paired)
        assertArrayEquals(first.deviceId, second.deviceId)
        assertArrayEquals(first.staticKey.publicKey, second.staticKey.publicKey)
        assertEquals(1, keys.created)
        assertEquals(1, paired.list().size)
    }

    @Test
    fun `a lost or foreign key drops all pairings and the device id`() {
        for (change in listOf<(Keys) -> Unit>({ it.stored = null }, { it.stored = SoftwareKeyAgreement.generate() })) {
            val keys = Keys()
            val paired = PairedKeyFile(file)
            val first = Identity.load(identityFile, keys, paired)
            paired.add(key())
            change(keys)
            val second = Identity.load(identityFile, keys, paired)
            assertFalse(first.deviceId.contentEquals(second.deviceId))
            assertTrue(paired.list().isEmpty() && PairedKeyFile(file).list().isEmpty())
        }
    }

    @Test
    fun `a damaged identity file drops pairings but keeps the key`() {
        val keys = Keys()
        val paired = PairedKeyFile(file)
        Identity.load(identityFile, keys, paired)
        paired.add(key())
        identityFile.writeText("garbage")
        Identity.load(identityFile, keys, paired)
        assertEquals(1, keys.created)
        assertTrue(paired.list().isEmpty())
    }

    @Test
    fun `a key that cannot be read right now is an error, nothing is lost`() {
        val keys = Keys()
        val paired = PairedKeyFile(file)
        val first = Identity.load(identityFile, keys, paired)
        paired.add(key())
        keys.failure = IllegalStateException("keystore busy")
        assertThrows(IllegalStateException::class.java) { Identity.load(identityFile, keys, paired) }
        assertEquals(1, paired.list().size)
        keys.failure = null
        assertArrayEquals(first.deviceId, Identity.load(identityFile, keys, paired).deviceId)
    }

    @Test
    fun `a wrapped key is kept only sealed, and stays the same`() {
        val place = File(dir, "static")
        var lost = false
        var busy = false
        val seal = object : Seal {
            override fun seal(plain: ByteArray) = byteArrayOf(7) + plain.map { (it.toInt() xor 0x5a).toByte() }
            override fun open(sealed: ByteArray): ByteArray? = if (busy) throw IllegalStateException("keystore busy") else if (lost) null else seal(sealed.copyOfRange(1, sealed.size)).copyOfRange(1, sealed.size)
        }
        val keys = WrappedKeyProvider(AtomicTextFile(place), seal)
        assertNull(keys.load())
        val first = keys.create()
        val second = checkNotNull(keys.load())
        assertArrayEquals(first.publicKey, second.publicKey)
        val peer = SoftwareKeyAgreement.generate()
        assertArrayEquals(peer.agree(first.publicKey), second.agree(peer.publicKey))

        busy = true
        assertThrows(IllegalStateException::class.java) { keys.load() }
        busy = false
        lost = true
        assertNull(keys.load())
        lost = false
        place.writeText("garbage")
        assertNull(keys.load())
    }

    @Test
    fun `peer tags and INFO bytes`() {
        val a = key()
        assertEquals(peerTag(a), peerTag(a.copyOf()))
        assertNotEquals(peerTag(a), peerTag(key()))
        assertArrayEquals(byteArrayOf(1, 0, 0), BleUuids.info(0))
        assertArrayEquals(byteArrayOf(1, 0x01, 0x80.toByte()), BleUuids.info(0x180))
        assertThrows(IllegalArgumentException::class.java) { BleUuids.info(0x10000) }
    }
}
