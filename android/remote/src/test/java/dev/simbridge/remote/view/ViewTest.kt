package dev.simbridge.remote.view

import com.google.protobuf.ByteString
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.memoryDb
import dev.simbridge.remote.store.AesSeal
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.store.PhoneSms
import dev.simbridge.remote.sync.Drafts
import dev.simbridge.remote.sync.MmsMedia
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.remote.sync.Pictures
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.ScheduledText
import dev.simbridge.remote.sync.SimChoices
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.ZoneOffset
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ViewTest {
    private val noon = 1_795_435_200_000L // 12:00 UTC
    private val minute = 60_000L
    private val day = 24 * 60 * minute

    private fun message(id: Long, at: Long, outgoing: Boolean = false, sub: Int = 1, status: MessageStatus = MessageStatus.DELIVERED, mms: MmsContent? = null) =
        Message(id, 1, at, id, "t$id", outgoing, status, false, sub, false, mms)

    private fun conversation(id: Long, address: String, members: List<String> = emptyList()) =
        Conversation(id, address, id, noon, "", false, MessageStatus.SENT, 1, true, 0, pinned = false, muted = false, complete = false, members = members)

    private fun contact(name: String, number: String = "", key: String = name) = Contact(key, name, listOf(ContactNumber(number)))

    // ------------------------------------------------------------ a conversation

    @Test
    fun daysAndWhatBelongsTogether() {
        val items = ConversationItem.of(
            listOf(message(1, noon), message(2, noon + minute), message(3, noon + 10 * minute), message(4, noon + 60 * minute), message(5, noon + day)),
            emptyList(), ZoneOffset.UTC,
        )
        assertEquals(listOf("d1", "m1", "m2", "m3", "d4", "m4", "d5", "m5"), items.map { it.key })
        assertEquals(listOf(false, true, false, false, false), items.filterIsInstance<ConversationItem.Bubble>().map { it.joins })
    }

    @Test
    fun theStateStandsUnderTheLastOneAndUnderWhatIsNotDone() {
        val items = ConversationItem.of(
            listOf(
                message(1, noon, true, status = MessageStatus.FAILED), message(2, noon, true, status = MessageStatus.DELIVERED), message(3, noon, true, status = MessageStatus.SENT), message(4, noon),
            ),
            emptyList(), ZoneOffset.UTC,
        ).filterIsInstance<ConversationItem.Bubble>()
        assertEquals(listOf(true, false, true, false), items.map { it.showsStatus })
    }

    @Test
    fun groupsSayWhoAndSimsSayWhich() {
        fun from(sender: String) = MmsContent(1, 1, sender, "", false, false, emptyList())
        val items = ConversationItem.of(
            listOf(message(1, noon, mms = from("a")), message(2, noon + 1, mms = from("a")), message(3, noon + 2, sub = 2, mms = from("b")), message(4, noon + 3, outgoing = true, sub = 2)),
            listOf(ScheduledText("x", 1, "a", "later", 1, noon + day, ScheduledText.State.WAITING)), ZoneOffset.UTC,
        )
        assertEquals(listOf("d1", "w1", "m1", "m2", "i3", "w3", "m3", "m4", "sx"), items.map { it.key })
    }

    @Test
    fun theWindowGrowsFromHereAndThenFromThePhone() = runTest {
        val db = memoryDb()
        val store = MessageStore(db)
        fun sms(id: Long) = PhoneSms(id, 7, "+15550100", "t$id", noon + id, false, MessageStatus.DELIVERED, 1)
        store.addHistory((51L..100).map(::sms))
        val thread = store.conversations().single().id
        var asked = 0
        val window = ConversationWindow(backgroundScope, store, thread, fetchOlder = {
            asked++
            store.addHistory((1L..50).map(::sms))
            store.markComplete(thread)
            false
        }, io = EmptyCoroutineContext)
        runCurrent()
        assertTrue(window.state.value.loaded)
        assertEquals(40, window.state.value.messages.size)
        window.older()
        runCurrent()
        assertEquals(50, window.state.value.messages.size)
        assertEquals("what is here first", 0, asked)
        assertTrue(window.state.value.hasOlder)
        window.older()
        runCurrent()
        assertEquals(1, asked)
        assertEquals(100, window.state.value.messages.size)
        assertFalse(window.state.value.hasOlder)
        window.older()
        runCurrent()
        assertEquals(1, asked)
        // New ones come by themselves.
        store.receive(sms(101), null)
        runCurrent()
        assertEquals("t101", window.state.value.messages.last().text)
    }

    @Test
    fun whatWasFoundFarBackIsInTheWindow() = runTest {
        val store = MessageStore(memoryDb())
        store.addHistory((1L..500).map { PhoneSms(it, 7, "+15550100", "t$it", noon + it, false, MessageStatus.DELIVERED, 1) })
        val found = store.search("t120").single()
        val window = ConversationWindow(backgroundScope, store, found.thread, { false }, wanted = found.id, io = EmptyCoroutineContext)
        runCurrent()
        assertTrue(window.state.value.messages.any { it.id == found.id })
    }

    // ------------------------------------------------------------ lists

    @Test
    fun howLongAgo() {
        fun at(ms: Long) = When.of(ms, noon, ZoneOffset.UTC)
        assertEquals(When.TODAY, at(noon - 11 * 60 * minute))
        assertEquals(When.TODAY, at(noon + day))
        assertEquals(When.YESTERDAY, at(noon - 13 * 60 * minute))
        assertEquals(When.WEEK, at(noon - 6 * day))
        assertEquals(When.OLDER, at(noon - 7 * day))
    }

    private fun call(id: Long, address: String, kind: CallKind, at: Long = noon - id * minute) = CallRow(id, address, at, 0, kind, 1, false)

    @Test
    fun callsOfOnePersonAreOneRow() {
        val calls = listOf(
            call(1, "+989125550132", CallKind.MISSED), call(2, "0912 555 0132", CallKind.MISSED), call(3, "09125550132", CallKind.INCOMING), call(4, "", CallKind.INCOMING), call(5, "", CallKind.INCOMING),
            call(6, "", CallKind.INCOMING, noon - day),
        )
        assertEquals(listOf(listOf(1L, 2L), listOf(3L), listOf(4L, 5L), listOf(6L)), CallGroup.of(calls, ZoneOffset.UTC).map { it.ids })
        val directory = Directory(listOf(contact("مریم", "+989125550132")))
        fun found(query: String, missed: Boolean = false) = CallGroup.filter(calls, missed, query, directory).map { it.id }
        assertEquals(listOf(1L, 2L), found("", missed = true))
        assertEquals(listOf(1L, 2L, 3L), found("مريم"))
        assertEquals(listOf(1L, 2L, 3L), found("۵۵۵۰"))
        assertEquals(emptyList<Long>(), found("x"))
    }

    @Test
    fun theSearchFindsPeopleAndTexts() {
        val store = MessageStore(memoryDb())
        store.addHistory(
            listOf(
                PhoneSms(1, 1, "+15550100", "کتابِ كهنه", noon, false, MessageStatus.DELIVERED, 1), PhoneSms(2, 2, "+15550101", "کتاب من", noon, false, MessageStatus.DELIVERED, 1),
                PhoneSms(3, 2, "+15550101", "کتاب", noon + 1, false, MessageStatus.DELIVERED, 1), PhoneSms(4, 3, "MyBank", "hello", noon, false, MessageStatus.DELIVERED, 1),
            ),
        )
        val all = store.conversations()
        fun run(query: String) = MessageSearch.run(query, all, Directory(listOf(contact("کتابدار", "+15550100")))) { q, matches -> store.search(q, matches = matches) }.map { it.conversation.address to it.message?.text }
        assertEquals("who first, and each once", listOf("+15550100" to null, "+15550101" to "کتاب"), run("كتاب"))
        assertEquals(listOf<Pair<String, String?>>("MyBank" to null), run("mybank"))
        assertEquals(listOf<Pair<String, String?>>("+15550101" to null), run("5550101"))
        assertEquals(emptyList<Any>(), run("  "))
    }

    @Test
    fun contactsStandUnderTheirLetters() {
        val sections = ContactSection.of(listOf(contact("Zoë"), contact("Émile"), contact("42 Taxi"), contact("eva"), contact("آرش"), contact("اکبر")), "", String.CASE_INSENSITIVE_ORDER)
        assertEquals(listOf("E", "Z", "ا", "#"), sections.map { it.letter })
        assertEquals(1, ContactSection.of(listOf(contact("Zoë"), contact("Dan")), "zoe", String.CASE_INSENSITIVE_ORDER).single().contacts.size)
        assertEquals("Dan", ContactSection.filter(listOf(contact("Zoë", "0912"), contact("Dan", "+989125550132")), "09125550").single().name)
    }

    @Test
    fun whichSim() {
        val info = PhoneSnapshot(sims = listOf(PhoneSnapshot.Sim(10, 0, "a", "a", "", 0), PhoneSnapshot.Sim(20, 1, "b", "b", "", 0)))
        val wish = mapOf("125550132".takeLast(9) to 20)
        assertEquals(10, SimRule.choose(info, 10, wish, "09125550132", 20, 20))
        assertEquals(20, SimRule.choose(info, null, wish, "+98 912 555 0132", 10, 10))
        assertEquals("a SIM that is gone counts for nothing", 10, SimRule.choose(info, 30, emptyMap(), "x", 40, 10))
        assertEquals(10, SimRule.choose(info, null, emptyMap(), "x", 0, 0))
        assertEquals("before the phone told its SIMs", 0, SimRule.choose(PhoneSnapshot(), null, emptyMap(), "x", 5, 0))
    }

    @Test
    fun blockedSendersAreAside() {
        val list = listOf(conversation(1, "MyBank"), conversation(2, "+15550100"), conversation(3, "", listOf("a", "b")))
        val rules = listOf(Rule(Rule.Kind.SENDER, "mybank", calls = false, messages = true), Rule(Rule.Kind.PREFIX, "+1555", calls = true, messages = true))
        assertEquals(listOf(listOf(3L), listOf(1L, 2L)), Aside.split(list, rules) { false }.toList().map { l -> l.map { it.id } })
        assertEquals("the user wrote there", listOf(2L, 3L), Aside.split(list, rules) { it == 2L }.first.map { it.id })
        assertEquals(3, Aside.split(list, rules.map { it.copy(messages = false) }) { false }.first.size)
    }

    // ------------------------------------------------------------ what is kept

    @Test
    fun wishesAndDraftsOutliveTheProcess() {
        val db = memoryDb()
        SimChoices(db).set(20, listOf("+98 912 555 0132", "MyBank"))
        assertEquals(20, SimChoices(db).subscription("09125550132"))
        assertNull(SimChoices(db).subscription("MyBank"))
        SimChoices(db).set(null, listOf("0912 555 0132"))
        assertNull(SimChoices(db).subscription("09125550132"))
        Drafts(db).set(3, "half a ")
        assertEquals(mapOf(3L to "half a "), Drafts(db).state.value)
        Drafts(db).apply { set(3, " ") }
        assertEquals(emptyMap<Long, String>(), Drafts(db).state.value)
    }

    // ------------------------------------------------------------ pictures

    private class PullLink(val answer: (FilePull) -> FileChunk) : PhoneLink {
        override val state = MutableStateFlow(RemoteState(RemoteState.Phase.CONNECTED, "p", 1, TransportKind.GATT))
        val pulls = ArrayList<FilePull>()
        override suspend fun request(envelope: Envelope.Builder, timeoutMs: Long): Envelope {
            pulls += envelope.filePull
            return Envelope.newBuilder().setFileChunk(answer(envelope.filePull)).build()
        }

        override suspend fun requestOn(session: Long, envelope: Envelope.Builder, timeoutMs: Long) = request(envelope, timeoutMs)
    }

    private fun part(size: Long, thumbnail: Boolean = true) = MmsAttachment(9, "image/jpeg", size, "a.jpg", thumbnail)
    private fun content(part: MmsAttachment) = MmsContent(1, noon, "a", "", false, false, listOf(part))
    private fun serve(bytes: ByteArray) = { pull: FilePull ->
        val end = minOf(bytes.size, pull.offset.toInt() + pull.length)
        FileChunk.newBuilder().setOffset(pull.offset).setTotal(bytes.size.toLong()).setData(ByteString.copyFrom(bytes, pull.offset.toInt(), end - pull.offset.toInt())).build()
    }

    @Test
    fun anOriginalComesInPiecesAndIsKeptEncrypted() = runTest {
        val bytes = ByteArray(10_000) { it.toByte() }
        val link = PullLink(serve(bytes))
        val folder = Files.createTempDirectory("pictures").toFile()
        val media = MmsMedia(link, Pictures(folder, AesSeal(ByteArray(32))))
        val part = part(10_000)
        assertArrayEquals(bytes, media.original(content(part), part))
        assertEquals(3, link.pulls.size)
        assertArrayEquals(bytes, media.original(content(part), part))
        assertEquals("from here the second time", 3, link.pulls.size)
        val file = folder.listFiles()!!.single()
        assertFalse(file.readBytes().toList().windowed(16).any { it == bytes.take(16) })
        media.forget(listOf(content(part).key(part)))
        assertEquals(0, folder.listFiles()!!.size)
    }

    @Test
    fun whatIsTooLargeForBluetoothWaitsForWifi() = runTest {
        val bytes = ByteArray(400_000)
        val link = PullLink(serve(bytes))
        val media = MmsMedia(link, Pictures(null, AesSeal(ByteArray(32))))
        val part = part(400_000)
        val key = content(part).key(part)
        assertNull(media.original(content(part), part))
        assertEquals(MmsMedia.Fetch.NeedsWifi, media.state.value[key])
        assertEquals(0, link.pulls.size)
        link.state.value = link.state.value.copy(wifiSession = 2)
        media.connected()
        assertNull(media.state.value[key])
        assertEquals(400_000, media.original(content(part), part)!!.size)
        val huge = part(11L shl 20)
        assertNull(media.original(content(huge), huge))
        assertEquals(MmsMedia.Fetch.TooLarge, media.state.value[key])
    }

    @Test
    fun answersThatDoNotFitAreNotUsed() = runTest {
        val part = part(100)
        for (wrong in listOf<(FilePull) -> FileChunk>(
            { FileChunk.newBuilder().setTotal(100).build() },
            { FileChunk.newBuilder().setTotal(100).setOffset(5).setData(ByteString.copyFrom(ByteArray(10))).build() },
            { FileChunk.newBuilder().setTotal(5).setData(ByteString.copyFrom(ByteArray(10))).build() },
            { throw LinkFailure(LinkFailure.Kind.CONNECTION_LOST) },
        )) {
            val media = MmsMedia(PullLink(wrong), Pictures(null, AesSeal(ByteArray(32))))
            assertNull(media.original(content(part), part))
            assertEquals(MmsMedia.Fetch.Failed, media.state.value[content(part).key(part)])
        }
        val gone = MmsMedia(PullLink { throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.NOT_FOUND) }, Pictures(null, AesSeal(ByteArray(32))))
        assertNull(gone.original(content(part), part))
        assertEquals(MmsMedia.Fetch.Gone, gone.state.value[content(part).key(part)])
    }

    @Test
    fun aThumbnailIsAskedForOnceAConnection() = runTest {
        var works = false
        val link = PullLink { if (works) FileChunk.newBuilder().setTotal(3).setData(ByteString.copyFrom(ByteArray(3))).build() else throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.NOT_FOUND) }
        val media = MmsMedia(link, Pictures(null, AesSeal(ByteArray(32))))
        val part = part(100)
        assertNull(media.thumbnail(content(part), part))
        assertNull(media.thumbnail(content(part), part))
        assertEquals(1, link.pulls.size)
        works = true
        media.connected()
        assertEquals(3, media.thumbnail(content(part), part)!!.size)
        assertTrue(link.pulls.last().thumbnail)
        val none = part(100, thumbnail = false)
        assertNull(media.thumbnail(content(none), none))
        assertEquals(2, link.pulls.size)
    }
}
