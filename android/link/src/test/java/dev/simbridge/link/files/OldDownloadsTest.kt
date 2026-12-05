package dev.simbridge.link.files

import org.junit.Assert.assertEquals
import org.junit.Test

/** Android 8 and 9 keep received files in SimBridge's own folder: names that the other device chose must stay names. */
class OldDownloadsTest {
    @Test
    fun `a name never leaves the folder`() {
        assertEquals("photo.jpg", OldDownloads.safeName("photo.jpg"))
        assertEquals("passwd", OldDownloads.safeName("../../etc/passwd"))
        assertEquals("x.txt", OldDownloads.safeName("a\\b\\x.txt"))
        assertEquals("file", OldDownloads.safeName(".."))
        assertEquals("file", OldDownloads.safeName("."))
        assertEquals("file", OldDownloads.safeName("dir/"))
        assertEquals("file", OldDownloads.safeName(""))
        assertEquals("ab.txt", OldDownloads.safeName("a\u0000b.txt"))
        assertEquals("ab.txt", OldDownloads.safeName("a:*?\"<>|b.txt"))
        assertEquals("سند.pdf", OldDownloads.safeName("سند.pdf"))
        assertEquals(120, OldDownloads.safeName("x".repeat(300) + ".txt").length)
        assertEquals(true, OldDownloads.safeName("x".repeat(300) + ".txt").endsWith(".txt"))
    }

    @Test
    fun `a second file of the same name gets a number`() {
        assertEquals("a.txt", OldDownloads.freeName("a.txt") { false })
        assertEquals("a (1).txt", OldDownloads.freeName("a.txt") { it == "a.txt" })
        assertEquals("a (3).txt", OldDownloads.freeName("a.txt") { it in setOf("a.txt", "a (1).txt", "a (2).txt") })
        assertEquals("README (1)", OldDownloads.freeName("README") { it == "README" })
        assertEquals(".profile (1)", OldDownloads.freeName(".profile") { it == ".profile" })
        assertEquals("x.tar (1).gz", OldDownloads.freeName("x.tar.gz") { it == "x.tar.gz" })
    }
}
