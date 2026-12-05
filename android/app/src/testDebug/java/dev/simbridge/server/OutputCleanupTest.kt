package dev.simbridge.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class OutputCleanupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun result(name: String, vararg files: String) = File(tmp.root, "base/$name").apply {
        mkdirs()
        files.forEach { File(this, it).writeText("x") }
    }

    @Test fun cleanupDeletesOnlyOurResults() {
        val base = File(tmp.root, "base")
        val a = result("20261121-133535", "report.json", "capture-voice_downlink.wav")
        val empty = result("20261123-103127")
        val keep = listOf(
            result("notes", "report.json"),
            result("20261121-1335", "report.json"),
            result("20261122-000000", "report.json", "other.txt"),
            result("20261122-000001").also { File(it, "sub").mkdirs() },
        )
        val outside = File(tmp.root, "outside").apply { mkdirs(); File(this, "report.json").writeText("x") }
        Files.createSymbolicLink(File(base, "20261122-000002").toPath(), outside.toPath())
        val linkInside = result("20261122-000003")
        Files.createSymbolicLink(File(linkInside, "a.wav").toPath(), File(outside, "report.json").toPath())

        assertEquals(listOf(a, empty), OutputCleanup.plan(base))
        assertTrue("planning deletes nothing", a.exists() && File(a, "report.json").exists())
        assertEquals(2, OutputCleanup.delete(base))
        assertFalse(a.exists() || empty.exists())
        assertTrue(keep.all { it.exists() } && File(outside, "report.json").exists() && linkInside.exists())
        assertEquals(0, OutputCleanup.delete(base))
    }

    @Test fun cleanupDoesNotFollowALinkedBase() {
        result("20261121-133535", "report.json")
        val link = File(tmp.root, "link")
        Files.createSymbolicLink(link.toPath(), File(tmp.root, "base").toPath())
        assertEquals(0, OutputCleanup.delete(link))
        assertEquals(0, OutputCleanup.delete(File(tmp.root, "missing")))
    }
}
