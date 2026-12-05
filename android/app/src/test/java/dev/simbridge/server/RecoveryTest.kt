package dev.simbridge.server

import dev.simbridge.server.Supervisor.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The supervisor and the door together, wired as in [ServerLink], on a clock of their own. */
class RecoveryTest {
    private var time = 0L
    private var supervisorAt: Long? = null
    private var doorAt: Long? = null
    private val launchedAt = mutableListOf<Long>()
    private var cancelled = 0

    /** What adb answers when it is asked; null: nothing yet. */
    private var answer: (() -> Unit)? = null

    private val phone = object : WirelessDoor.World {
        override var wireless: Boolean? = false
        override val developer = true
        override val usb = false
        override var mayWrite = true
        override val boot = 2
        override var memory = DoorMemory(seenBoot = 1, seenOn = true, networks = listOf("home"))
        override fun now() = time
        override fun write(on: Boolean): Boolean {
            wireless = on
            return true
        }

        override fun timer(delayMs: Long?) {
            doorAt = delayMs?.let { time + it }
        }
    }
    private val supervisor: Supervisor = Supervisor(
        object : Supervisor.Effects {
            override fun timer(delayMs: Long?) {
                supervisorAt = delayMs?.let { time + it }
            }

            override fun launch(replace: Boolean) = door.ask()
            override fun stopServer() = Unit
            override fun changed(state: State, detail: String) {
                if (state == State.CONNECTED) door.onConnected()
                if (state == State.BACKOFF) door.onFailed(false)
            }
        },
        Backoff(Supervisor.FIRST_MS, Supervisor.MAX_MS, Random(1)),
    )
    private val door: WirelessDoor = WirelessDoor(phone, object : WirelessDoor.Out {
        override fun go() {
            launchedAt += time
            answer?.invoke()
        }

        override fun blocked(block: Block) {
            cancelled++
            supervisor.onBlocked(block.says)
        }

        override fun unblocked() = supervisor.onWay()
        override fun working(text: String) = supervisor.note(text)
    })

    private fun later(ms: Long) {
        val end = time + ms
        while (true) {
            val next = listOfNotNull(supervisorAt, doorAt).minOrNull()?.takeIf { it <= end } ?: break
            time = maxOf(time, next)
            if (supervisorAt?.let { it <= time } == true) {
                supervisorAt = null
                supervisor.onTimer()
            } else {
                doorAt = null
                door.onTimer()
            }
        }
        time = end
    }

    private fun wifi(id: Long?) = door.onWifi(id?.let { WirelessDoor.Wifi(it, "home") })

    private fun bootCompleted() {
        door.start()
        supervisor.enable()
        door.recover()
    }

    private val day = 24 * 3_600_000L

    @Test fun `the phone starts, Wi-Fi comes an hour later, the helper is back seconds after that`() {
        answer = { supervisor.onLaunched(Supervisor.Launched.STARTED) }
        bootCompleted()
        later(3_600_000)
        assertEquals(State.WAITING, supervisor.state)
        assertEquals(Block.NO_WIFI, door.block)
        assertNull("no timer", supervisorAt ?: doorAt)
        wifi(1)
        later(10_000)
        assertEquals(State.AWAIT_ATTACH, supervisor.state)
        supervisor.onConnected()
        assertEquals(1, launchedAt.size)
        assertEquals(true, phone.wireless)
        assertNull(door.block)
    }

    @Test fun `Wi-Fi is there already`() {
        answer = { supervisor.onLaunched(Supervisor.Launched.STARTED) }
        bootCompleted()
        wifi(1)
        later(15_000)
        assertEquals(State.AWAIT_ATTACH, supervisor.state)
        assertTrue("$launchedAt", launchedAt.single() <= 10_000)
    }

    @Test fun `the broadcast comes twice and the system restarts the service`() {
        bootCompleted()
        wifi(1)
        bootCompleted()
        later(9_000)
        bootCompleted()
        later(60_000)
        assertEquals(1, launchedAt.size)
    }

    @Test fun `the port is not found`() {
        answer = { supervisor.onLaunchFailed("Wireless debugging was not found.", needsUser = false) }
        bootCompleted()
        wifi(1)
        later(120_000)
        assertTrue("soon again and again: $launchedAt", launchedAt.size >= 4)
        later(day)
        assertTrue("${launchedAt.size} in a day", launchedAt.size < 400)
        answer = { supervisor.onLaunched(Supervisor.Launched.STARTED) }
        val before = launchedAt.size
        later(Supervisor.MAX_MS * 12 / 10)
        assertTrue("found in the end", launchedAt.size > before)
    }

    @Test fun `the pairing was revoked`() {
        answer = {
            door.onFailed(true)
            supervisor.onLaunchFailed("adbd does not know this app. Pair first.", needsUser = true)
        }
        bootCompleted()
        wifi(1)
        later(day)
        assertTrue("${launchedAt.size} in a day", launchedAt.size in 2..30)
        // Paired again.
        answer = { supervisor.onLaunched(Supervisor.Launched.STARTED) }
        val before = launchedAt.size
        door.retry()
        supervisor.onWay()
        later(Supervisor.FIRST_MS)
        assertEquals(before + 1, launchedAt.size)
    }

    @Test fun `Wi-Fi goes in the middle of a start`() {
        bootCompleted()
        wifi(1)
        later(10_000)
        assertEquals(State.STARTING, supervisor.state)
        val before = cancelled
        wifi(null)
        assertEquals(before + 1, cancelled)
        assertEquals(State.WAITING, supervisor.state)
        later(day)
        assertEquals(1, launchedAt.size)
        wifi(2)
        later(10_000)
        assertEquals(2, launchedAt.size)
    }

    @Test fun `without the permission one thing is left to do, and it is enough`() {
        phone.mayWrite = false
        answer = { supervisor.onLaunched(Supervisor.Launched.STARTED) }
        bootCompleted()
        wifi(1)
        later(day)
        assertEquals(Block.OFF, door.block)
        assertTrue(launchedAt.isEmpty())
        phone.wireless = true
        door.onSetting()
        assertEquals(State.AWAIT_ATTACH, supervisor.state)
    }

    @Test fun `turned off by the user it stays off`() {
        bootCompleted()
        later(10_000)
        door.stop()
        supervisor.disable()
        wifi(1)
        later(day)
        assertEquals(State.OFF, supervisor.state)
        assertTrue(launchedAt.isEmpty())
        assertEquals(false, phone.wireless)
    }

    @Test fun `a server that lives is not started again`() {
        bootCompleted()
        later(1_000)
        supervisor.onConnected()
        wifi(1)
        later(day)
        assertTrue(launchedAt.isEmpty())
        assertEquals("nothing was needed", false, phone.wireless)
    }
}
