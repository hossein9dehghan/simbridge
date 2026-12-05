package dev.simbridge.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.channels.FileChannel
import java.nio.channels.FileLock

/** Asks for the lock from another process, as the new server does. */
object LockProbe {
    @JvmStatic fun main(args: Array<String>) = println(if (RandomAccessFile(args[0], "rw").channel.tryLock() != null) "free" else "held")

    fun ask(file: File): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), LockProbe::class.java.name, file.path).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().trim().lines().last()
    }
}

class HeldLockTest {
    @get:Rule val folder = TemporaryFolder()

    /** As Android's stream for a descriptor: closing it leaves the descriptor open. */
    private class NotTheOwner(fd: FileDescriptor) : FileOutputStream(fd) {
        override fun close() = Unit
    }

    /** As libcore's: knows its locks only weakly, so that closing it frees nothing. */
    private class ForgetfulLock(channel: FileChannel, private val log: MutableList<String>) : FileLock(channel, 0, Long.MAX_VALUE, false) {
        override fun isValid() = true
        override fun release() {
            log += "released"
        }
    }

    @Test fun anotherProcessGetsItAtOnceAlsoAfterACollection() {
        val file = folder.newFile()
        val raf = RandomAccessFile(file, "rw")
        val held = HeldLock.take(NotTheOwner(raf.fd).channel, {})!!
        held.write("4711")
        assertEquals("held", LockProbe.ask(file))
        repeat(3) { System.gc() }
        assertEquals("held", LockProbe.ask(file))
        held.release()
        assertEquals("free", LockProbe.ask(file))
        assertEquals("4711", file.readText())
        raf.close()
    }

    @Test fun theLockItselfIsKeptAndLetGoOfByItself() {
        val log = ArrayList<String>()
        var weak: WeakReference<FileLock>? = null
        val channel = RandomAccessFile(folder.newFile(), "rw").channel
        val held = HeldLock.take(channel, { log += "closed" }) { ForgetfulLock(it, log).also { l -> weak = WeakReference(l) } }
        repeat(5) { System.gc(); Thread.sleep(10) }
        assertNotNull("not lost to the collector", weak!!.get())
        held!!.release()
        assertEquals("the lock before the descriptor", listOf("released", "closed"), log)
        assertFalse(channel.isOpen)
    }

    @Test fun whatWasNotGotLeavesNothingOpen() {
        var closed = false
        val channel = RandomAccessFile(folder.newFile(), "rw").channel
        assertNull(HeldLock.take(channel, { closed = true }) { null })
        assertTrue(closed)
        assertFalse(channel.isOpen)
    }

    @Test fun takenAgainInTheSameProcess() {
        val file = folder.newFile()
        repeat(3) { n ->
            val raf = RandomAccessFile(file, "rw")
            val held = HeldLock.take(raf.channel, raf::close)!!
            held.write("n".repeat(5 - n))
            assertEquals("held", LockProbe.ask(file))
            held.release()
            assertEquals(5 - n, file.readText().length)
        }
        assertEquals("free", LockProbe.ask(file))
    }
}
