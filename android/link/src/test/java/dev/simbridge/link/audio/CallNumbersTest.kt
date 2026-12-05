package dev.simbridge.link.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallNumbersTest {
    private var now = 1_000_000L
    private val numbers = CallNumbers { now }

    @Test fun smallestAndLargestOfACall() {
        numbers.add("app ms=5000 up=250 down_db=-12 knobs=0/0/2")
        now += 5_000
        numbers.add("server ms=5000 cap=250 source=downlink/float silent=-/ear")
        numbers.add("app ms=5000 up=240 down_db=-30 knobs=0/0/2")
        assertEquals("call1 app seconds=10 up=240..250 down_db=-30..-12 knobs=0/0/2\ncall1 server seconds=5 cap=250 source=downlink/float\n".replace(" silent=-/ear", ""), numbers.text().replace(" silent=-/ear", ""))
        assertTrue("silent=-/ear" in numbers.text())
    }

    @Test fun theLastThreeCallsTheNewestFirst() {
        for (call in 1..5) {
            numbers.add("app ms=5000 up=$call")
            now += 5_000
            numbers.add("app ms=5000 up=$call")
            now += CallNumbers.GAP_MS
        }
        assertEquals(listOf("call1 app seconds=10 up=5", "call2 app seconds=10 up=4", "call3 app seconds=10 up=3"), numbers.text().trim().lines())
    }

    @Test fun whatIsNotKnownStaysOut() {
        for (line in listOf(
            "", "app", "caller name=Sara", "app ms=5000 number=+4917012345678 up=1", "app ms=1 up=09123456789", "app ms=1 source=Sara", "app ms=1 via=192.168.1.4", "app ms=1 silent=mic/ear/Sara",
            "screen SCREEN_ON", "app ms=1 up=۱۲۳", "app ms=1 knobs=a/b/c",
        )) numbers.add(line)
        val text = numbers.text()
        for (word in listOf("Sara", "number", "0912", "192", "SCREEN", "۱", "caller", "a/b")) assertFalse(word, word in text)
        assertEquals("", CallNumbers { now }.text())
    }

    @Test fun everyNumberOfTheMetersIsKnown() {
        val files = listOf("src/main/java/dev/simbridge/link/audio", "../app/src/main/java/dev/simbridge/server").flatMap { java.io.File(it).listFiles().orEmpty().toList() }
        val names = files.flatMap { f -> Regex("""(?:meter\??\.|^\s+)(?:count|max|total|show|beat)\("([a-z_]+)"""", RegexOption.MULTILINE).findAll(f.readText()).map { it.groupValues[1] } }.toSet()
        assertTrue("$names", names.size > 30)
        for (name in names) {
            val fresh = CallNumbers { now }
            val value = mapOf("source" to "call/16", "silent" to "mic/-", "knobs" to "0/0/2", "open_ms" to "1/2/3", "echo_way" to "240ms/-26", "via" to "TCP")[name] ?: "7"
            fresh.add("app ms=5000 $name=$value")
            assertTrue(name, "$name=$value" in fresh.text())
        }
    }
}
