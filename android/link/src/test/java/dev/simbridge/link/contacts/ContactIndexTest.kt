package dev.simbridge.link.contacts

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

class ContactIndexTest {
    private val path = File(tempDir(), "contacts")
    private var epochs = 100L
    private fun load(max: Int = 1_000) = ContactIndex.load(AtomicTextFile(path), { epochs++ }, max)

    private fun ContactIndex.see(vararg now: Triple<Long, String, Long>) = update { each -> now.forEach { (id, key, at) -> each(ContactStamp(id, key, at)) } }
    private fun ContactIndex.names() = all().map { it.lookupKey }.toList()
    private fun ContactIndex.changes(since: Long) = after(since).map { (if (it.deleted) "-" else "") + it.lookupKey }.toList()

    @Test
    fun `new, changed, gone and back`() {
        val i = load()
        i.see(Triple(1, "a", 1), Triple(2, "b", 1), Triple(3, "c", 1))
        assertEquals(listOf("a", "b", "c"), i.changes(0))
        assertEquals(3L, i.last)
        i.see(Triple(1, "a", 1), Triple(2, "b", 2), Triple(3, "c", 1))
        assertEquals(listOf("b"), i.changes(3))
        assertEquals(listOf("a", "c", "b"), i.changes(0))
        val before = i.last
        i.see(Triple(1, "a", 1), Triple(2, "b", 2), Triple(3, "c", 1))
        assertEquals("nothing happened", before, i.last)
        i.see(Triple(1, "a", 1), Triple(2, "b", 2))
        assertEquals(listOf("-c"), i.changes(before))
        assertEquals("no tombstones for who has nothing", listOf("a", "b"), i.names())
        assertEquals(listOf("a", "b", "-c"), i.changes(0))
        val gone = i.last
        i.see(Triple(1, "a", 1), Triple(2, "b", 2), Triple(9, "c", 1))
        assertEquals(listOf("c"), i.changes(gone))
        assertEquals(listOf("a", "b", "c"), i.changes(0))
    }

    @Test
    fun `a clock that goes back is a change too`() {
        val i = load()
        i.see(Triple(1, "a", 5))
        i.see(Triple(1, "a", 4))
        assertEquals(listOf("a"), i.changes(1))
    }

    @Test
    fun `merges and splits, with tombstones first`() {
        val i = load()
        i.see(Triple(1, "a", 1), Triple(2, "b", 1))
        i.see(Triple(1, "a.b", 2))
        assertEquals(setOf("-a", "-b"), i.changes(2).take(2).toSet())
        assertEquals("a.b", i.changes(2).last())
        val merged = i.last
        i.see(Triple(1, "a", 3), Triple(4, "b", 3))
        assertEquals(listOf("-a.b", "a", "b"), i.changes(merged))
        assertEquals(listOf("a", "b"), i.names())
        val split = i.last
        i.see(Triple(7, "a", 3), Triple(4, "b", 3))
        assertEquals("another id, for example after a restored backup", listOf("a"), i.changes(split))
    }

    @Test
    fun `it is on the disk and survives a restart`() {
        val i = load()
        i.see(Triple(1, "ä /\n۱", 1), Triple(2, "b", 1), Triple(3, "c", 1))
        i.see(Triple(1, "ä /\n۱", 1), Triple(2, "b", 2))
        val again = load()
        assertEquals(i.epoch to i.last, again.epoch to again.last)
        for (since in 0L..i.last) assertEquals(i.changes(since), again.changes(since))
        again.see(Triple(1, "ä /\n۱", 1), Triple(2, "b", 2))
        assertEquals(i.last, again.last)
        val text = path.readText()
        assertFalse("ä" in text)
    }

    @Test
    fun `an unchanged scan does not write`() {
        val i = load()
        i.see(Triple(1, "a", 1))
        path.delete()
        i.see(Triple(1, "a", 1))
        assertFalse(path.exists())
    }

    @Test
    fun `an epoch is written before it is used, also for an empty phone`() {
        val i = load()
        i.see()
        assertEquals(i.epoch, load().epoch)
        assertTrue(i.knows(0))
        assertFalse(i.knows(1))
    }

    @Test
    fun `a damaged file starts over with another epoch`() {
        val i = load()
        i.see(Triple(1, "a", 1), Triple(2, "b", 1))
        val good = path.readText()
        val bad = listOf(
            "", "x", good.replace("simbridge-contacts-1", "simbridge-contacts-2"), good.replace(" 2 0\n", " 2\n"), good + "x\n", good + "3 1 1 0 YQ\n",
            good.replace("2 2 1 0", "1 2 1 0"), good.replace("2 2 1 0", "2 2 1 x"), good.replace("2 2 1 0 Yg", "2 2 1 0 YQ"), good.replace("Yg", "*"), good.replace("1 1 1 0", "0 1 1 0"),
        )
        for (text in bad) {
            path.writeText(text)
            val fresh = load()
            assertNotEquals(text, i.epoch, fresh.epoch)
            assertEquals(text, emptyList<String>(), fresh.changes(0))
            assertEquals(0L, fresh.last)
        }
        path.writeText(good)
        assertEquals(i.epoch, load().epoch)
    }

    @Test
    fun `old tombstones are dropped, and who missed them is told`() {
        var i = load(max = 3)
        i.see(*(1L..10L).map { Triple(it, "k$it", 1L) }.toTypedArray())
        for (gone in 1L..5L) i.see(*(gone + 1..10L).map { Triple(it, "k$it", 1L) }.toTypedArray())
        assertEquals(listOf("-k3", "-k4", "-k5"), i.changes(12))
        repeat(2) {
            assertFalse("k1 and k2 are unknown", i.knows(10) || i.knows(11))
            assertTrue(i.knows(12) && i.knows(15))
            assertFalse(i.knows(16) || i.knows(-1) || i.knows(0))
            i = load(max = 3)
        }
    }

    @Test
    fun `a failed scan changes nothing on the disk`() {
        val i = load()
        i.see(Triple(1, "a", 1), Triple(2, "b", 1))
        try {
            i.update { each ->
                each(ContactStamp(1, "a", 9))
                error("provider gone")
            }
        } catch (_: IllegalStateException) {
            // as the caller does
        }
        assertEquals(listOf("a", "b"), load().changes(0))
    }

    /** Whatever happens, and whenever the receiver asks: it ends up with exactly what is there. */
    @Test
    fun `random histories converge`() {
        val random = Random(3)
        repeat(200) {
            path.delete()
            var index = load()
            val now = LinkedHashMap<String, Pair<Long, Long>>()
            val mine = HashMap<String, Long>()
            var token = 0L
            repeat(30) {
                repeat(random.nextInt(4)) {
                    val key = "k" + random.nextInt(8)
                    if (random.nextInt(3) == 0) now.remove(key) else now[key] = random.nextInt(5).toLong() to random.nextInt(5).toLong()
                }
                if (random.nextInt(5) == 0) index = load()
                index.see(*now.map { Triple(it.value.first, it.key, it.value.second) }.toTypedArray())
                if (random.nextInt(3) == 0) {
                    assertTrue(index.knows(token))
                    val part = index.after(token).toList().let { if (random.nextBoolean()) it.take(2) else it }
                    for (e in part) {
                        if (e.deleted) mine.remove(e.lookupKey) else mine[e.lookupKey] = e.updatedAtMs
                        token = e.revision
                    }
                }
            }
            for (e in index.after(token).toList()) if (e.deleted) mine.remove(e.lookupKey) else mine[e.lookupKey] = e.updatedAtMs
            assertEquals(now.mapValues { it.value.second }, mine)
        }
    }
}
