package dev.simbridge.ui.remote

import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.OutgoingJob
import dev.simbridge.remote.store.RowKind
import dev.simbridge.ui.remote.notify.NoticeBook
import dev.simbridge.ui.remote.notify.NoticePort
import dev.simbridge.ui.remote.notify.NoticeSettings
import dev.simbridge.ui.remote.notify.NoticeSource
import dev.simbridge.ui.remote.notify.Shown
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticesTest {
    private class Source : NoticeSource {
        override var reading: Long? = null
        val people = HashMap<Long, Conversation>()
        val texts = HashMap<Long, MutableList<Message>>()
        var missed = emptyList<CallRow>()

        override fun conversation(thread: Long) = people[thread]
        override fun unread(thread: Long): List<Message> = texts[thread].orEmpty()
        override fun newMissed() = missed
    }

    private class Port : NoticePort {
        val shown = LinkedHashMap<String, Shown>()
        val posts = ArrayList<Shown>()
        override fun post(shown: Shown) {
            posts += shown
            this.shown[shown.key] = shown
        }

        override fun cancel(key: String) {
            shown.remove(key)
        }

        override fun posted(): Set<String> = shown.keys.toSet()
    }

    private val source = Source()
    private val port = Port()
    private var settings = NoticeSettings()
    private val book = NoticeBook(source, port) { settings }
    private var ids = 0L

    private fun arrives(thread: Long, text: String, address: String = "+15550100", members: List<String> = emptyList(), mms: MmsContent? = null) = runBlocking {
        source.people.getOrPut(thread) { Conversation(thread, address, thread, 0, "", false, MessageStatus.DELIVERED, 1, true, 1, pinned = false, muted = false, complete = true, members = members) }
        val m = Message(++ids, thread, ids, ids, text, false, MessageStatus.DELIVERED, false, 1, true, mms)
        source.texts.getOrPut(thread) { ArrayList() } += m
        book.message(Notice(m.id, thread, address, text, 1))
        m
    }

    private fun read(thread: Long, id: Long? = null) = runBlocking {
        source.texts[thread]!!.removeAll { id == null || it.id == id }
        book.clear(RowKind.SMS, listOfNotNull(id))
    }

    private fun thread(id: Long) = port.shown[Shown.threadKey(id)] as Shown.Thread?

    @Test
    fun aConversationIsOneNotice() {
        arrives(1, "a")
        arrives(1, "b")
        arrives(2, "c", address = "MyBank")
        assertEquals(setOf("thread-1", "thread-2"), port.shown.keys)
        assertEquals(listOf("a", "b"), thread(1)!!.lines.map { it.text })
        assertTrue(thread(1)!!.alert)
        assertTrue(thread(1)!!.canReply)
        assertFalse("a name cannot be answered", thread(2)!!.canReply)
    }

    @Test
    fun whatWasReadOnAnyPhoneGoesWithoutASound() {
        val first = arrives(1, "a")
        arrives(1, "b")
        read(1, first.id)
        assertEquals(listOf("b"), thread(1)!!.lines.map { it.text })
        assertFalse(thread(1)!!.alert)
        read(1)
        assertNull(thread(1))
    }

    @Test
    fun whatTheUserWipedAwayDoesNotComeBack() {
        arrives(1, "a")
        port.shown.clear()
        source.texts[2] = ArrayList()
        read(2)
        assertEquals(emptySet<String>(), port.shown.keys)
    }

    @Test
    fun nothingIsSaidOfTheConversationOnTheScreen() {
        source.reading = 1
        arrives(1, "a")
        assertEquals(0, port.posts.size)
        source.reading = 2
        arrives(1, "b")
        assertEquals(1, port.posts.size)
        runBlocking { book.notSent(OutgoingJob(1, 2, "c", "+1", "t", 1), false) }
        assertEquals(1, port.posts.size)
    }

    @Test
    fun theSettingsCount() = runBlocking {
        settings = NoticeSettings(messages = false, missed = false, battery = false)
        arrives(1, "a")
        book.missed(listOf(CallRow(1, "+1", 1, 0, CallKind.MISSED, 1, true)))
        book.lowBattery(10)
        assertEquals(0, port.posts.size)
        // What did not go out is always said.
        book.notSent(OutgoingJob(1, 2, "c", "+1", "t", 1), true)
        assertEquals(listOf<Shown>(Shown.NotSent(1, 2, "+1", true)), port.posts)
    }

    @Test
    fun aCodeGetsItsButtonOnlyWhileItIsTheNewest() {
        arrives(1, "Your code: 482913")
        assertTrue(thread(1)!!.hasCode)
        arrives(1, "Never mind")
        assertFalse(thread(1)!!.hasCode)
        // The text of the code is nowhere but in the line.
        assertFalse(thread(1)!!.key.contains("482913"))
    }

    @Test
    fun groupsSayWhoAndCannotBeAnswered() {
        arrives(1, "hi", address = "", members = listOf("+1", "+2"), mms = MmsContent(1, 1, "+2", "", false, false, emptyList()))
        assertEquals("+2", thread(1)!!.lines.single().sender)
        assertFalse(thread(1)!!.canReply)
    }

    @Test
    fun aReplyStandsThereUntilItIsRead() {
        arrives(1, "Your code: 1234")
        book.replied(1, "thanks", 99)
        assertEquals(listOf(false, true), thread(1)!!.lines.map { it.mine })
        assertFalse(thread(1)!!.alert)
        assertFalse(thread(1)!!.hasCode)
        read(1)
        assertNull(thread(1))
        book.replied(1, "late", 99)
        assertNull("nothing is unread any more", thread(1))
    }

    @Test
    fun onlyTheNewestAreSaid() {
        repeat(30) { arrives(1, "t$it") }
        assertEquals((22..29).map { "t$it" }, thread(1)!!.lines.map { it.text })
    }

    @Test
    fun missedCalls() = runBlocking {
        fun call(id: Long, address: String) = CallRow(id, address, id, 0, CallKind.MISSED, 1, true)
        source.missed = listOf(call(1, "+989125550132"))
        book.missed(listOf(call(2, "09125550132"), call(3, "")))
        val shown = port.shown[Shown.MISSED] as Shown.Missed
        assertEquals(listOf(3L, 2L, 1L), shown.calls.map { it.id })
        assertEquals(listOf("", "09125550132"), NoticeBook.callers(shown.calls))
        assertTrue(shown.alert)
        // Seen in the list.
        source.missed = emptyList()
        book.refresh()
        assertEquals(emptySet<String>(), port.shown.keys)
    }

    @Test
    fun openingAConversationTakesItsNoticesAway() = runBlocking {
        arrives(1, "a")
        arrives(2, "b")
        book.notSent(OutgoingJob(9, 1, "c", "+1", "t", 1), false)
        book.opened(1)
        assertEquals(setOf("thread-2"), port.shown.keys)
    }
}
