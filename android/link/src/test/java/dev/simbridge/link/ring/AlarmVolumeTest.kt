package dev.simbridge.link.ring

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AlarmVolumeTest {
    private class Stream(var now: Int) : AlarmStream {
        var refuses = false
        override val max = 15
        override var volume: Int
            get() = now
            set(value) {
                if (!refuses) now = value
            }
    }

    private val file = File(tempDir(), "ring_volume")
    private val stream = Stream(4)
    private fun volume() = AlarmVolume(stream, AtomicTextFile(file))

    @Test
    fun `raised and put back`() {
        val v = volume()
        assertTrue(v.raise())
        assertEquals(15, stream.now)
        assertFalse(v.lowered())
        stream.now = 14
        assertTrue("a volume key", v.lowered())
        v.restore()
        assertEquals(4, stream.now)
        assertFalse(file.exists())
        assertFalse(v.lowered())
    }

    @Test
    fun `a volume key counts too where nothing had to be raised`() {
        stream.now = 15
        val v = volume()
        assertTrue(v.raise())
        stream.now = 13
        assertTrue(v.lowered())
        v.restore()
        assertEquals(15, stream.now)
    }

    @Test
    fun `the next process puts it back`() {
        volume().raise()
        volume().recover()
        assertEquals(4, stream.now)
        assertFalse(file.exists())
        volume().recover()
        assertEquals(4, stream.now)
    }

    @Test
    fun `but not what somebody changed since`() {
        volume().raise()
        stream.now = 9
        volume().recover()
        assertEquals(9, stream.now)
        assertFalse(file.exists())
    }

    @Test
    fun `a file that says nothing changes nothing`() {
        file.writeText("x\n")
        volume().recover()
        assertEquals(4, stream.now)
        assertFalse(file.exists())
    }

    @Test
    fun `a phone that does not let us says so`() {
        stream.refuses = true
        assertFalse(volume().raise())
    }

    @Test
    fun `nothing is raised that could not be put back`() {
        file.mkdirs()
        File(file, "in the way").writeText("")
        assertFalse(volume().raise())
        assertEquals(4, stream.now)
    }
}
