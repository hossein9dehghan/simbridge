package dev.simbridge.remote.store

import dev.simbridge.link.key.Seal
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.v1.Contact as ContactMessage
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.remote.JdbcSql
import dev.simbridge.remote.memoryDb
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StoreTest {
    private val sql = JdbcSql()
    private val db = memoryDb(sql)
    private val store = MessageStore(db)

    private fun sms(id: Long, date: Long = id * 1000, text: String = "text $id", address: String = "+15550100", thread: Long = 1, outgoing: Boolean = false, status: MessageStatus = if (outgoing) MessageStatus.SENT else MessageStatus.DELIVERED) =
        PhoneSms(id, thread, address, text, date, outgoing, status, 1)

    private fun announce(sms: PhoneSms, reading: Long? = null) = store.receive(sms, reading) as MessageStore.Received.Announce

    @Test
    fun aPushedMessageIsUnreadAndAnnouncedOnce() {
        val notice = announce(sms(1)).notice
        assertEquals("text 1", notice.text)
        assertEquals(1, store.unreadCount())
        // Not told yet: the repeat tells it.
        assertTrue(store.receive(sms(1), null) is MessageStore.Received.Announce)
        store.markAnnounced(notice.message)
        assertEquals(MessageStore.Received.Known(notice.thread), store.receive(sms(1), null))
        assertEquals(1, store.latest(notice.thread, 10).messages.size)
    }

    @Test
    fun theSameIdWithAnotherDateIsAnotherMessage() {
        announce(sms(1, 1000))
        announce(sms(1, 2000, text = "new one"))
        assertEquals(2, store.latest(store.conversations().single().id, 10).messages.size)
    }

    @Test
    fun whatIsLookedAtIsNotUnread() {
        val thread = announce(sms(1)).notice.thread
        store.markRead(thread)
        announce(sms(2), reading = thread)
        assertEquals(0, store.unreadCount())
    }

    @Test
    fun blockedSendersAreQuiet() {
        assertTrue(store.receive(sms(1), null, aside = true) is MessageStore.Received.Known)
        assertEquals(0, store.unreadCount())
        assertTrue(store.receive(sms(1), null) is MessageStore.Received.Known)
    }

    @Test
    fun historyIsNeverUnread() {
        val result = store.addHistory(listOf(sms(3), sms(2), sms(1)))
        assertEquals(3, result.added)
        assertEquals(0, store.unreadCount())
        assertEquals(0, store.addHistory(listOf(sms(3))).added)
        // Pushed after the history brought it: still news.
        assertTrue(store.receive(sms(3), null) is MessageStore.Received.Announce)
        assertEquals(1, store.unreadCount())
    }

    @Test
    fun oneNumberInTwoNotationsIsOneConversation() {
        store.addHistory(listOf(sms(1, address = "0912 555 0132"), sms(2, address = "+989125550132"), sms(3, address = "00989125550132"), sms(4, address = "MyBank")))
        assertEquals(listOf("MyBank", "+989125550132"), store.conversations().map { it.address })
        assertNotNull(store.find("09125550132"))
        assertNull(store.find("+15550199"))
    }

    @Test
    fun sendingOnce() {
        val thread = store.open("+15550100")
        assertTrue(store.conversations().isEmpty())
        val id = store.addOutgoing("hello", thread, 2, 5_000)!!
        val job = store.beginAttempt(id, 5_000)!!
        assertEquals("hello", job.text)
        assertEquals(listOf(id), store.interrupted().map { it.id })
        // Another attempt has the same id, as long as the phone did not give up on it.
        assertEquals(job.clientId, store.beginAttempt(id, 6_000)!!.clientId)
        store.markAccepted(id, job.clientId)
        assertTrue(store.interrupted().isEmpty())
        assertNull(store.markFailed(id, job.clientId, unconfirmed = true))
        assertEquals(thread, store.applyStatus(job.clientId, 77, MessageStatus.SENT))
        store.applyStatus(job.clientId, 77, MessageStatus.DELIVERED)
        // Late ones change nothing.
        store.applyStatus(job.clientId, 77, MessageStatus.SENT)
        assertEquals(MessageStatus.DELIVERED, store.message(id)!!.status)
        assertNull(store.beginAttempt(id, 7_000))
    }

    @Test
    fun aFailedOneGetsANewIdAndKeepsItsPlace() {
        val thread = store.open("+15550100")
        val id = store.addOutgoing("hello", thread, 2, 5_000)!!
        val job = store.beginAttempt(id, 5_000)!!
        store.applyStatus(job.clientId, 77, MessageStatus.FAILED)
        val again = store.beginAttempt(id, 6_000)!!
        assertNotEquals(job.clientId, again.clientId)
        // The phone's row of the failed attempt does not come back.
        store.addHistory(listOf(sms(77, 5_100, "hello", outgoing = true, status = MessageStatus.FAILED)))
        assertEquals(1, store.latest(thread, 10).messages.size)
    }

    @Test
    fun withoutAnAnswerTheSameIdIsUsedAgain() {
        val thread = store.open("+15550100")
        val id = store.addOutgoing("hello", thread, 2, 5_000)!!
        val job = store.beginAttempt(id, 5_000)!!
        assertEquals(thread, store.markFailed(id, job.clientId, unconfirmed = true))
        assertTrue(store.message(id)!!.unconfirmed)
        assertEquals(job.clientId, store.beginAttempt(id, 6_000)!!.clientId)
    }

    @Test
    fun theHistoryRecognizesWhatWasSentFromHere() {
        val thread = store.open("0912 555 0132")
        val id = store.addOutgoing("hello", thread, 2, 100_000)!!
        val job = store.beginAttempt(id, 100_000)!!
        store.addHistory(listOf(sms(9, 101_500, "hello", "+989125550132", outgoing = true)))
        assertEquals(1, store.latest(thread, 10).messages.size)
        assertEquals(MessageStatus.SENT, store.message(id)!!.status)
        // And the report that comes after it.
        store.applyStatus(job.clientId, 9, MessageStatus.DELIVERED)
        assertEquals(MessageStatus.DELIVERED, store.message(id)!!.status)
    }

    @Test
    fun theReportAfterTheHistoryBroughtATwin() {
        val thread = store.open("+15550100")
        val id = store.addOutgoing("hello", thread, 2, 100_000)!!
        val job = store.beginAttempt(id, 100_000)!!
        // Too far away in time to be known as the same.
        store.addHistory(listOf(sms(9, 5_000_000, "hello", outgoing = true)))
        assertEquals(2, store.latest(thread, 10).messages.size)
        store.applyStatus(job.clientId, 9, MessageStatus.SENT)
        assertEquals(1, store.latest(thread, 10).messages.size)
    }

    @Test
    fun itsOwnMessagesAreNeverAboveWhatTheyAnswer() {
        val thread = announce(sms(1, 1_000_000)).notice.thread
        val id = store.addOutgoing("hello", thread, 0, 500)!!
        assertEquals(id, store.latest(thread, 10).messages.last().id)
    }

    @Test
    fun pages() {
        store.addHistory((1L..25L).map { sms(it) })
        val thread = store.conversations().single().id
        val last = store.latest(thread, 10)
        assertEquals((16L..25L).map { it * 1000 }, last.messages.map { it.dateMs })
        assertTrue(last.hasOlder)
        val before = store.older(thread, last.messages.first().cursor, 10)
        assertEquals((6L..15L).map { it * 1000 }, before.messages.map { it.dateMs })
        val after = store.newer(thread, before.messages.first().cursor, 10)
        assertEquals(before.messages, after.messages)
        assertTrue(after.hasNewer)
        assertEquals(1L to 1000L, store.historyPosition(thread))
        store.markComplete(thread)
        assertNull(store.historyPosition(thread))
    }

    @Test
    fun deletingAConversationHere() {
        val thread = announce(sms(5)).notice.thread
        store.setPinned(thread, true)
        store.deleteConversation(thread)
        assertTrue(store.conversations().isEmpty())
        // Neither it nor anything older comes back; what is new does.
        assertEquals(0, store.addHistory(listOf(sms(5), sms(4))).added)
        assertTrue(store.conversations().isEmpty())
        announce(sms(6))
        assertEquals(1, store.conversations().size)
        assertFalse(store.conversations().single().pinned)
        assertNull(store.historyPosition(thread)?.takeIf { it.second == 0L })
    }

    @Test
    fun readingAndWishes() {
        val thread = announce(sms(1)).notice.thread
        announce(sms(2))
        assertEquals(ReadBound(1, RowId(2, 2000), null), store.readBound(thread))
        assertEquals(2, store.unreadRows(RowKind.SMS).size)
        assertTrue(store.markRead(thread))
        store.markUnread(thread)
        // The user's wish is not asked about.
        assertTrue(store.unreadRows(RowKind.SMS).isEmpty())
        assertEquals(1, store.unreadCount())
        store.markRead(thread)
        assertEquals(0, store.unreadCount())
    }

    @Test
    fun whatHasToBeAskedToDelete() {
        val thread = announce(sms(1)).notice.thread
        announce(sms(2))
        val own = store.addOutgoing("not sent yet", thread, 0, 9_000)!!
        val (there, here) = store.deletionsOfConversation(thread)
        assertEquals(RowId(2, 2000, "+15550100"), there.single().rows.single())
        assertTrue(there.single().andOlder)
        assertEquals(listOf(own), here)
        val (some, none) = store.deletions(store.latest(thread, 10).messages.map { it.id })
        assertEquals(listOf(RowId(1, 1000, "+15550100"), RowId(2, 2000, "+15550100")), some.single().rows)
        assertEquals(listOf(own), none)
    }

    private fun mms(id: Long, date: Long, group: Boolean = false, downloaded: Boolean = true, text: String = "") = PhoneMms(
        id, 7, date, false, MessageStatus.DELIVERED, 1, "+15550100", if (group) listOf("+15550101") else emptyList(), group, "", text, false, !downloaded,
        listOf(MmsAttachment(id * 10, "image/jpeg", 1000, "a.jpg", true)),
    )

    @Test
    fun mmsInTheSameConversationAsItsSms() {
        val thread = announce(sms(1, thread = 7)).notice.thread
        val result = store.addMms(listOf(mms(1, 5_000)), isNews = true, reading = null)
        assertEquals(MmsKind.PICTURES, result.notices.single().mms)
        assertEquals(thread, result.notices.single().thread)
        val message = store.latest(thread, 10).messages.last()
        assertEquals("a.jpg", message.mms!!.parts.single().name)
        assertEquals(MmsKind.PICTURES, store.conversations().single().lastMms)
        assertEquals(1, store.addMms(listOf(mms(1, 5_000)), true, null).notices.size) // not announced yet
        store.markAnnounced(message.id)
        assertTrue(store.addMms(listOf(mms(1, 5_000)), true, null).notices.isEmpty())
        // SMS row 1 and MMS row 1 are different things.
        assertEquals(2, store.latest(thread, 10).messages.size)
    }

    @Test
    fun theContentTakesThePlaceOfItsNotice() {
        store.addMms(listOf(mms(3, 100_000, downloaded = false)), isNews = false, reading = null)
        store.addMms(listOf(mms(4, 160_000)), isNews = true, reading = null)
        val messages = store.latest(store.conversations().single().id, 10).messages
        assertEquals(listOf(4L), messages.map { it.mms!!.id })
    }

    @Test
    fun groups() {
        store.addMms(listOf(mms(1, 5_000, group = true)), isNews = true, reading = null)
        announce(sms(1))
        assertEquals(2, store.conversations().size)
        val group = store.conversations().first { it.members.isNotEmpty() }
        assertEquals(listOf("+15550100", "+15550101"), group.members)
        assertNull(store.addOutgoing("x", group.id, 0, 1))
    }

    @Test
    fun nothingReadableIsInTheFile() {
        val file = File.createTempFile("store", ".db").apply { delete() }
        val onDisk = JdbcSql(file)
        val db = memoryDb(onDisk)
        MessageStore(db).receive(PhoneSms(1, 1, "+989125550132", "the secret words", 1000, false, MessageStatus.DELIVERED, 1), null)
        CallStore(db).add(listOf(PhoneCall(1, "+989125550132", 1000, 5, CallKind.INCOMING, 1)), null)
        ContactStore(db).apply(listOf(ContactMessage.newBuilder().setLookupKey("key-mina").setDisplayName("Mina Secret").addNumbers(PhoneNumber.newBuilder().setNumber("+989125550132")).build()), ContactProgress("t"), false)
        db.close()
        val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
        for (word in listOf("secret words", "5550132", "550132", "Mina", "key-mina")) assertFalse(word, word in bytes)
        assertEquals("the secret words", MessageStore(memoryDb(JdbcSql(file))).conversations().single().lastText)
        file.delete()
    }

    @Test
    fun aFailedChangeLeavesNothingBehind() {
        announce(sms(1))
        sql.broken = true
        try {
            store.receive(sms(2), null)
            error("not thrown")
        } catch (_: IllegalStateException) {
        }
        sql.broken = false
        assertEquals(1, store.latest(1, 10).messages.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun whoLooksSeesEveryChange() = runTest {
        val seen = ArrayList<Int>()
        val job = launch { store.watchUnread().collect { seen += it } }
        runCurrent()
        announce(sms(1))
        runCurrent()
        announce(sms(2))
        runCurrent()
        CallStore(db).add(listOf(PhoneCall(1, "", 1, 1, CallKind.MISSED, 1)), 0)
        runCurrent()
        assertEquals(listOf(0, 1, 2), seen)
        job.cancel()
    }

    @Test
    fun search() {
        store.addHistory((1L..700L).map { sms(it, text = if (it == 3L) "Where is the KEY?" else "text $it") })
        assertEquals(listOf(3000L), store.search("key").map { it.dateMs })
    }

    @Test
    fun calls() {
        val calls = CallStore(db)
        assertNull(calls.newestMs())
        val missed = PhoneCall(2, "+15550100", 2000, 0, CallKind.MISSED, 1)
        assertTrue(calls.add(listOf(PhoneCall(1, "", 1000, 5, CallKind.INCOMING, 1), missed), null).newMissed.isEmpty())
        val result = calls.add(listOf(missed, PhoneCall(3, "+15550101", 3000, 0, CallKind.MISSED, 1), PhoneCall(4, "x", 3500, 0, CallKind.BLOCKED, 1)), 500)
        assertEquals(listOf(3000L), result.newMissed.map { it.dateMs })
        assertEquals(listOf(3000L, 2000L, 1000L), calls.list().map { it.dateMs })
        assertEquals(1, calls.newMissedCount())
        assertTrue(calls.markSeen())
        assertFalse(calls.markSeen())
        // Android corrects a row.
        assertTrue(calls.add(listOf(PhoneCall(1, "+15550102", 1000, 6, CallKind.INCOMING, 1)), null).changed)
        val gone = calls.list().first()
        calls.remove(listOf(gone.id))
        assertFalse(calls.add(listOf(PhoneCall(3, "+15550101", 3000, 0, CallKind.MISSED, 1)), 500).changed)
        assertEquals(3500L, calls.newestMs())
        assertEquals(RowId(4, 3500, "x"), calls.deletionOfAll().first.single().rows.single())
    }

    private fun person(key: String, name: String, vararg numbers: String) =
        ContactMessage.newBuilder().setLookupKey(key).setDisplayName(name).addAllNumbers(numbers.map { PhoneNumber.newBuilder().setNumber(it).setNormalized(Addresses.cleaned(it)).build() }).build()

    @Test
    fun contacts() {
        val contacts = ContactStore(db)
        val full = contacts.progress().startOver()
        contacts.apply(listOf(person("a", "Ali", "+989125550132"), person("b", " ", "+15550100")), full.copy(token = "1"), dropsOthers = false)
        assertEquals(listOf("+15550100", "Ali"), contacts.list().map { it.name })
        assertEquals("1", contacts.progress().token)
        assertTrue(contacts.progress().full)
        val directory = Directory(contacts.list())
        assertEquals("Ali", directory.of("0912 555 0132")!!.name)
        assertNull(directory.of("0912 555 0133"))
        // Tombstones, and what a full sync did not bring.
        contacts.apply(listOf(person("a", "Ali", "+989125550132").toBuilder().setDeleted(true).build()), contacts.progress(), false)
        assertEquals(1, contacts.list().size)
        val again = contacts.progress().startOver()
        contacts.apply(listOf(person("c", "Carl", "+15550102")), again.copy(full = false), dropsOthers = true)
        assertEquals(listOf("Carl"), contacts.list().map { it.name })
    }

    @Test
    fun theKeyOfTheTexts() {
        val file = AtomicTextFile(File(Files.createTempDirectory("key").toFile(), "key"))
        val seal = object : Seal {
            var lost = false
            override fun seal(plain: ByteArray) = plain.reversedArray()
            override fun open(sealed: ByteArray) = if (lost) null else sealed.reversedArray()
        }
        assertNull(StoreKey(file, seal).load())
        val key = StoreKey(file, seal).create()
        assertTrue(key.contentEquals(StoreKey(file, seal).load()))
        seal.lost = true
        assertNull(StoreKey(file, seal).load())
        // A database of another key says so.
        assertTrue(db.isReadable())
        assertTrue(db.isReadable())
        assertFalse(PhoneDb(sql, AesSeal(ByteArray(32))).isReadable())
        assertNull(AesSeal(ByteArray(32)).open(ByteArray(5)))
    }

    @Test
    fun addresses() {
        assertTrue(Addresses.same("۰۹۱۲۵۵۵۰۱۳۲", "+98 912 555 0132"))
        assertFalse(Addresses.same("+1 912 555 0132", "+98 912 555 0132"))
        assertFalse(Addresses.same("110", "0110"))
        assertTrue(Addresses.same("MyBank", "mybank "))
        assertEquals("+989125550132", Addresses.cleaned("‪+989125550132‬"))
        assertFalse(Addresses.canReply("MyBank"))
    }
}
