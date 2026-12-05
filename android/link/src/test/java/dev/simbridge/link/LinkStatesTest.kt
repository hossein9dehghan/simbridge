package dev.simbridge.link

import org.junit.Assert.assertEquals
import org.junit.Test

class LinkStatesTest {
    private val queue = ArrayDeque<() -> Unit>()
    private val states = LinkStates { queue.addLast(it) }
    private val seen = ArrayList<LinkState>()
    private val listener: (LinkState) -> Unit = { seen += it }

    private fun drain() {
        while (queue.isNotEmpty()) queue.removeFirst()()
    }

    @Test
    fun `listeners run only when dispatched, see the newest state, and only changes are sent`() {
        states.listen(listener)
        states.update { it.copy(phase = LinkState.Phase.ON) }
        states.update { it.copy(wifi = true) }
        assertEquals(emptyList<LinkState>(), seen)
        assertEquals(LinkState(phase = LinkState.Phase.ON, wifi = true), states.current)
        drain()
        assertEquals(List(2) { states.current }, seen)
        states.update { it.copy(wifi = true) }
        assertEquals(0, queue.size)
    }

    @Test
    fun `a removed listener is not called, also for a change already under way`() {
        states.listen(listener)
        states.update { it.copy(wifi = true) }
        states.unlisten(listener)
        drain()
        assertEquals(emptyList<LinkState>(), seen)
    }

    @Test
    fun `a listener may remove itself`() {
        lateinit var self: (LinkState) -> Unit
        self = {
            seen += it
            states.unlisten(self)
        }
        states.listen(self)
        states.listen(listener)
        states.update { it.copy(wifi = true) }
        states.update { it.copy(wifi = false) }
        drain()
        assertEquals(3, seen.size)
    }
}
