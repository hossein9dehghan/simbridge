package dev.simbridge.boot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BootStartTest {
    private class Phone(override var unlocked: Boolean = true, var link: Boolean = true, var helper: Boolean = true) : BootStart.Phone {
        val done = mutableListOf<String>()
        var refuse = ""

        /** Storage cannot be read before the first unlock. */
        override val linkOn get() = check(unlocked).let { link }
        override val helperOn get() = check(unlocked).let { helper }
        override fun heard() = add("heard")
        override fun startLink() = add("link")
        override fun recoverHelper() = add("recover")
        override fun startHelper() = add("helper")
        override fun refused(what: String, e: RuntimeException) {
            done += "refused $what"
        }

        private fun add(what: String) {
            check(unlocked)
            if (what == refuse) throw IllegalStateException("not allowed from the background")
            done += what
        }
    }

    private fun run(phone: Phone, event: BootStart.Event = BootStart.Event.BOOT) = phone.also { BootStart(it).run(event) }.done

    @Test fun `what was on comes back, and the helper may recover before it starts`() {
        assertEquals(listOf("heard", "link", "recover", "helper"), run(Phone()))
        assertEquals(listOf("link", "recover", "helper"), run(Phone(), BootStart.Event.UPDATE))
    }

    @Test fun `what was off stays off`() {
        assertEquals(listOf("heard", "recover", "helper"), run(Phone(link = false)))
        assertEquals(listOf("heard", "link"), run(Phone(helper = false)))
        assertEquals(listOf("heard"), run(Phone(link = false, helper = false)))
    }

    @Test fun `before the first unlock nothing is even read`() {
        val phone = Phone(unlocked = false)
        assertTrue(run(phone).isEmpty())
        phone.unlocked = true
        assertEquals(listOf("heard", "link", "recover", "helper"), run(phone))
    }

    @Test fun `one that Android refuses does not stop the other`() {
        assertEquals(listOf("heard", "refused link", "recover", "helper"), run(Phone().apply { refuse = "link" }))
        assertEquals(listOf("heard", "link", "recover", "refused helper"), run(Phone().apply { refuse = "helper" }))
    }

    @Test fun `again and again is the same`() {
        val phone = Phone()
        repeat(3) { run(phone) }
        assertEquals(List(3) { listOf("heard", "link", "recover", "helper") }.flatten(), phone.done)
    }

    @Test fun `a restart that Android did not tell us of is noticed when the app is opened`() {
        var n = BootNotes().opened(5)
        assertEquals("the first time there is nothing to compare with", BootNotes(5), n)
        n = n.heard(6).opened(6)
        assertEquals(BootNotes(6), n)
        n = n.opened(7)
        assertEquals(BootNotes(7, missed = 7), n)
        assertEquals("opened again", n, n.opened(7))
        assertEquals("only late", BootNotes(7), n.heard(7))
        assertEquals("the next start is told of again", 8, n.heard(8).opened(8).known)
        assertEquals("unknown boot count", BootNotes(), BootNotes().opened(0).heard(0))
    }
}
