package dev.simbridge.link

import dev.simbridge.link.power.AwakeExecutor
import dev.simbridge.link.power.BroadcastWork
import dev.simbridge.link.power.CpuLock
import dev.simbridge.link.power.WakeHolds
import dev.simbridge.link.power.during
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class WakeHoldsTest {
    private var now = 1_000_000L
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var over = 0
    private val lock = object : CpuLock {
        override fun acquire(timeoutMs: Long) { log += "acquire $timeoutMs" }
        override fun release() { log += "release" }
    }
    private val holds = WakeHolds(lock, { now }, onOverLimit = { over++ })

    @Test
    fun `the lock is taken with the first hold and given back with the last`() {
        val a = holds.begin()
        val b = holds.begin()
        a.close()
        a.close()
        assertEquals(listOf("acquire 30000"), log)
        assertEquals(1, holds.open)
        b.close()
        b.close()
        assertEquals(listOf("acquire 30000", "release"), log)
        holds.during { }
        assertEquals(listOf("acquire 30000", "release", "acquire 30000", "release"), log)
        assertThrows(IllegalStateException::class.java) { holds.during { error("x") } }
        assertEquals(0, holds.open)
        assertEquals("release", log.last())
    }

    @Test
    fun `each hold has nearly its whole time, without a lock for each`() {
        val a = holds.begin()
        now += 1_000
        repeat(100) { holds.begin().close() }
        assertEquals(1, log.size)
        now += 2_000
        val b = holds.begin()
        assertEquals(listOf("acquire 30000", "acquire 30000"), log)
        a.close()
        now += 29_000
        b.close()
        assertEquals("release", log.last())
        assertEquals(0, over)
    }

    @Test
    fun `a hold over its limit is dropped and counted once, and gives nothing back twice`() {
        val late = holds.begin()
        now += 30_000
        holds.begin().close()
        assertEquals(1, over)
        assertEquals(listOf("acquire 30000", "acquire 30000", "release"), log)
        late.close()
        assertEquals(listOf("acquire 30000", "acquire 30000", "release"), log)
        val alone = holds.begin()
        now += 3_600_000
        alone.close()
        assertEquals(2, over)
        assertEquals("release", log.last())
        assertEquals(0, holds.open)
    }

    @Test
    fun `a short hold does not lengthen a long one`() {
        val long = holds.begin()
        now += 10_000
        holds.begin().close()
        assertEquals(listOf("acquire 30000", "acquire 30000", "acquire 20000"), log)
        now += 1_000
        long.close()
        assertEquals("release", log.last())
    }

    @Test
    fun `an executor holds from handing over until it has run, also when that fails or never happens`() {
        val inner = Executors.newSingleThreadScheduledExecutor()
        val executor = AwakeExecutor(inner, holds, 1_000)
        val inside = executor.submit<Int> { holds.open }.get() // submit goes through execute of the inner one
        assertEquals(0, inside)
        executor.execute { log += "open ${holds.open}" }
        eventually { log.any { it.startsWith("open") } } // or the next ones are held at the same time
        executor.execute { error("a bug") }
        val delayed = executor.schedule({ log += "delayed ${holds.open}" }, 30, TimeUnit.MILLISECONDS)
        assertEquals(true, holds.open >= 1)
        delayed.get()
        eventually { holds.open == 0 }
        val long = executor.schedule({ log += "long ${holds.open}" }, 1_100, TimeUnit.MILLISECONDS)
        assertEquals(0, holds.open)
        long.get()
        eventually { holds.open == 0 }
        assertTrue(log.containsAll(listOf("open 1", "delayed 1", "long 1")))
        inner.shutdown()
        assertThrows(RejectedExecutionException::class.java) { executor.execute { } }
        assertThrows(RejectedExecutionException::class.java) { executor.schedule({ }, 1, TimeUnit.MILLISECONDS) }
        assertEquals(0, holds.open)
        assertEquals("release", log.last())
        assertEquals(0, over)
    }

    @Test
    fun `broadcast work ends once, whatever happens`() {
        var done = 0
        val direct = BroadcastWork(holds, Runnable::run)
        var end: () -> Unit = {}
        direct.begin({ done++ }) { end = it }
        assertEquals(1 to 0, holds.open to done)
        end()
        end()
        assertEquals(0 to 1, holds.open to done)
        direct.begin({ done++ }) { error("a bug") }
        assertEquals(0 to 2, holds.open to done)
        BroadcastWork(holds) { throw RejectedExecutionException() }.begin({ done++ }) { }
        assertEquals(0 to 3, holds.open to done)
        assertThrows(IllegalStateException::class.java) { BroadcastWork(holds) { throw RejectedExecutionException() }.begin({ error("gone") }) { } }
        assertEquals(0, holds.open)
    }
}
