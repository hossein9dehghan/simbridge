package dev.simbridge.rows

import dev.simbridge.protocol.v1.PhoneAccess.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RowAccessTest {
    private class World : RowAccess.World {
        override var messagesWanted = false
        override var callsWanted = false
        override var given = false
        override var helper = false
        override var mayWrite = false
        override var mayWriteCalls = false
        val asked = ArrayList<Boolean>()
        private val answers = ArrayDeque<(Boolean?) -> Unit>()
        var changes = 0

        override fun allow(on: Boolean, then: (Boolean?) -> Unit) {
            asked += on
            answers += then
        }

        override fun changed() {
            changes++
        }

        fun answer(now: Boolean? = asked.last()) {
            if (now != null) mayWrite = now
            answers.removeFirst()(now)
        }
    }

    private val world = World()
    private val access = RowAccess(world)

    private fun connect(on: Boolean = true) {
        world.helper = on
        access.onHint()
    }

    @Test
    fun `off until the user wants it`() {
        connect()
        assertEquals(State.OFF, access.messages)
        assertEquals(State.OFF, access.calls)
        assertEquals(emptyList<Boolean>(), world.asked)
    }

    @Test
    fun `the server allows it and takes it back`() {
        connect()
        access.allowMessages(true)
        assertEquals("not before Android says so", State.NOT_YET, access.messages)
        world.answer()
        assertEquals(State.ON, access.messages)
        access.allowMessages(false)
        assertEquals("at once", State.OFF, access.messages)
        world.answer()
        assertEquals(listOf(true, false), world.asked)
        assertFalse(world.given)
    }

    @Test
    fun `without a server it waits for one`() {
        access.allowMessages(true)
        assertEquals(State.NOT_YET, access.messages)
        connect()
        world.answer()
        assertEquals(State.ON, access.messages)
        connect(false)
        assertEquals("the permission stays without the server", State.ON, access.messages)
        access.allowMessages(false)
        assertEquals(State.OFF, access.messages)
        connect()
        assertEquals("taken back as soon as it is there", listOf(true, false), world.asked)
    }

    @Test
    fun `what somebody else allowed is not taken back`() {
        world.mayWrite = true
        connect()
        assertEquals(emptyList<Boolean>(), world.asked)
        assertEquals(State.OFF, access.messages)
        access.allowMessages(true)
        assertEquals(State.ON, access.messages)
        access.allowMessages(false)
        assertEquals(emptyList<Boolean>(), world.asked)
    }

    @Test
    fun `a refusal is not asked again and again`() {
        connect()
        access.allowMessages(true)
        world.answer(false)
        access.onHint()
        access.onHint()
        assertEquals(listOf(true), world.asked)
        assertEquals(State.NOT_YET, access.messages)
        connect(false)
        connect()
        assertEquals("the next time it comes", listOf(true, true), world.asked)
    }

    @Test
    fun `switched while it is asked`() {
        connect()
        access.allowMessages(true)
        access.allowMessages(false)
        assertEquals(listOf(true), world.asked)
        world.answer()
        assertEquals("the last switch counts", listOf(true, false), world.asked)
        world.answer()
        assertFalse(world.mayWrite)
        assertEquals(State.OFF, access.messages)
    }

    @Test
    fun `no answer changes nothing and keeps the mark`() {
        connect()
        access.allowMessages(true)
        world.answer(null)
        assertTrue(world.given)
        access.allowMessages(false)
        assertEquals("nothing to take back", listOf(true), world.asked)
        world.mayWrite = true // it was done all the same
        connect(false)
        connect()
        assertEquals(listOf(true, false), world.asked)
    }

    @Test
    fun `calls are Android's permission and the switch`() {
        access.allowCalls(true)
        assertEquals(State.NOT_YET, access.calls)
        world.mayWriteCalls = true
        assertEquals(State.ON, access.calls)
        access.allowCalls(false)
        assertEquals(State.OFF, access.calls)
        assertEquals(emptyList<Boolean>(), world.asked)
    }
}
