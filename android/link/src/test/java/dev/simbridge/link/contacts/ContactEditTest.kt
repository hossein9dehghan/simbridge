package dev.simbridge.link.contacts

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.harness.FakeBook
import dev.simbridge.link.harness.FakeContacts
import dev.simbridge.link.rows.WishMemory
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.v1.Contact
import dev.simbridge.protocol.v1.ContactsSyncRequest
import dev.simbridge.protocol.v1.EditContact
import dev.simbridge.protocol.v1.EmailAddress
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.protocol.v1.StarContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ContactEditTest {
    private val time = FakeTime()
    private val phone = FakeContacts { time.now }
    private val book = FakeBook(phone)
    private val dir = tempDir()
    private fun saver() = ContactSaver(book, AtomicTextFile(File(dir, "saved")), { time.now }, edits = WishMemory(AtomicTextFile(File(dir, "edited"))))
    private var saver = saver()
    private val session = FakeSession()
    private val sync = ContactSync(phone, AtomicTextFile(File(dir, "index")), MapWatermarks(), { time.now }, time::later, { 1 }, { true })
    private val id = phone.add("Ali", "09121234567", "0213334444")

    init {
        phone.change(id) { p -> p.emails = listOf(phone.email("ali@example.com", "Home")) }
    }

    /** As the iPhone has it. */
    private fun contact(): Contact {
        time.advance(20_000)
        sync.onChanged()
        sync.onRequest(session.request(9) { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() })
        return session.sent.last().contactsPage.contactsList.single { it.lookupKey == "key-1" }
    }

    private fun edit(of: Contact = contact(), id: String = "e-1", change: EditContact.Builder.() -> Unit = {}): EditContact =
        EditContact.newBuilder().setClientId(id).setLookupKey(of.lookupKey).setVersion(of.version).setDisplayName(of.displayName)
            .addAllNumbers(of.numbersList).addAllEmails(of.emailsList).apply(change).build()

    private fun send(message: EditContact): Envelope {
        saver.onEdit(session.request(7) { editContact = message })
        return session.sent.last().also { assertEquals(7, it.inReplyTo) }
    }

    private fun star(starred: Boolean, key: String = "key-1"): Envelope {
        saver.onEdit(session.request(7) { starContact = StarContact.newBuilder().setLookupKey(key).setStarred(starred).build() })
        return session.sent.last()
    }

    private fun saved(e: Envelope) = assertTrue("${e.error.code}", e.hasContactSaved())
    private fun code(e: Envelope): Code = e.also { assertTrue(it.hasError()) }.error.also { assertEquals("", it.detail) }.code
    private val person get() = phone.people.getValue(id)

    @Test
    fun `what is sent is enough to edit it`() {
        val c = contact()
        assertEquals(listOf("mobile", "mobile"), c.numbersList.map { it.kind })
        assertTrue(c.numbersList.all { it.id > 0 } && c.emailsList.single().id > 0 && c.version.isNotEmpty())
        assertEquals("ali@example.com" to "home", c.emailsList.single().let { it.address to it.kind })
        person.editable = false
        phone.change(id) {}
        assertEquals("nothing of it can be edited", "", contact().version)
    }

    @Test
    fun `a contact that is not sent whole cannot be edited`() {
        phone.change(id) { p -> p.numbers = List(21) { phone.number("0912000000$it", "Mobile") } }
        assertEquals(20, contact().numbersCount)
        assertEquals("", contact().version)
    }

    @Test
    fun `only the differences are written`() {
        val before = person.numbers.map { it.id }
        saved(send(edit()))
        assertEquals("nothing to write", 0, book.edits)
        saved(send(edit(id = "e-2") { setNumbers(1, numbersList[1].toBuilder().setNumber("0215556666")) }))
        assertEquals(listOf("09121234567", "0215556666"), person.numbers.map { it.number })
        assertEquals("the other number is the same row", before[0], person.numbers[0].id)
        assertEquals("ali@example.com", person.emails.single().address)
    }

    @Test
    fun `name, kinds, e-mails, adding and deleting`() {
        val c = contact()
        saved(
            send(
                edit(c) {
                    displayName = " Ali Reza "
                    clearNumbers().addNumbers(c.getNumbers(0).toBuilder().setLabel("work")).addNumbers(PhoneNumber.newBuilder().setNumber("0911").setLabel("ویلا"))
                    clearEmails().addEmails(EmailAddress.newBuilder().setAddress("new@example.com").setLabel("work"))
                },
            ),
        )
        assertEquals("Ali Reza", person.name)
        assertEquals(listOf("09121234567" to "work", "0911" to "ویلا"), person.numbers.map { it.number to it.label })
        assertEquals(listOf("new@example.com" to "work"), person.emails.map { it.address to it.label })
    }

    @Test
    fun `changed meanwhile is a conflict and writes nothing`() {
        val mine = edit { displayName = "Other" }
        phone.change(id) { it.name = "Changed there" }
        assertEquals(Code.CONFLICT, code(send(mine)))
        assertEquals("Changed there", person.name)
        saved(send(edit(id = "e-2") { displayName = "Other" }))
        assertEquals("Other", person.name)
    }

    @Test
    fun `a change of what is not shown is no conflict`() {
        val mine = edit { displayName = "Other" }
        phone.change(id) { it.photo = ByteArray(10) }
        phone.change(id) { it.starred = true }
        saved(send(mine))
    }

    @Test
    fun `a repeat is answered and not written again, also after a restart`() {
        val mine = edit { displayName = "Other" }
        saved(send(mine))
        phone.change(id) { it.name = "Changed later" }
        saver = saver()
        saved(send(mine))
        assertEquals("Changed later", person.name)
        assertEquals(1, book.edits)
        assertFalse(File(dir, "edited").readText().contains("Other"))
        saver.forget(session.peerStaticKey)
        assertEquals(Code.CONFLICT, code(send(mine)))
    }

    @Test
    fun `a death between writing and noting it is made good by the repeat`() {
        val mine = edit { displayName = "Other" }
        book.afterEdit = { throw Error("killed") }
        assertNotNull(runCatching { send(mine) }.exceptionOrNull())
        book.afterEdit = {}
        saver = saver()
        saved(send(mine))
        assertEquals(1, book.edits)
    }

    @Test
    fun `refusals`() {
        val mine = edit { displayName = "Other" }
        assertEquals(Code.NOT_FOUND, code(send(mine.toBuilder().setLookupKey("nobody").build())))
        book.denied = true
        assertEquals(Code.PERMISSION_DENIED, code(send(mine)))
        assertEquals(Code.PERMISSION_DENIED, code(star(true)))
        book.denied = false
        person.editable = false
        assertEquals(Code.INVALID_ARGUMENT, code(send(mine)))
        assertEquals(0, book.edits)
        val plain = ContactSaver(book, AtomicTextFile(File(dir, "other")), { time.now })
        plain.onEdit(session.request(7) { editContact = mine })
        assertEquals(Code.UNSUPPORTED, code(session.sent.last()))
    }

    @Test
    fun `broken rules`() {
        val good = edit()
        assertNotNull(ContactEdits.check(good))
        fun bad(change: EditContact.Builder.() -> Unit) = assertNull(ContactEdits.check(good.toBuilder().apply(change).build()))
        bad { clientId = "a b" }
        bad { clearLookupKey() }
        bad { clearVersion() }
        bad { displayName = "  " }
        bad { displayName = "x".repeat(201) }
        bad { displayName = "a\nb" }
        bad { clearNumbers() }
        bad { addNumbers(PhoneNumber.newBuilder().setNumber("abc")) }
        bad { repeat(21) { addNumbers(PhoneNumber.newBuilder().setNumber("1")) } }
        bad { addEmails(EmailAddress.newBuilder().setAddress("nobody")) }
        bad { addEmails(EmailAddress.newBuilder().setAddress("a b@example.com")) }
        bad { addEmails(EmailAddress.newBuilder().setAddress("a@" + "b".repeat(200))) }
        bad { repeat(21) { addEmails(EmailAddress.newBuilder().setAddress("a@b")) } }
    }

    @Test
    fun `favourites both ways`() {
        assertFalse(contact().starred)
        saved(star(true))
        assertTrue(contact().starred)
        saved(star(true))
        phone.change(id) { it.starred = false }
        assertFalse(contact().starred)
        assertEquals(Code.NOT_FOUND, code(star(true, "nobody")))
        assertEquals(Code.INVALID_ARGUMENT, code(star(true, "")))
    }

    // ------------------------------------------------------------ the plan

    private fun row(id: Long, text: String, label: String = "Mobile", editable: Boolean = true) = CardEntry(id, text, label, label, editable)

    @Test
    fun `the same entry of two accounts is one for the user`() {
        val rows = listOf(row(1, "1"), row(2, "1"), row(3, "2"))
        val plan = ListPlan.of(rows, listOf(WantedEntry(1, "9", "Mobile"), WantedEntry(3, "2", "Mobile")))
        assertEquals(listOf(1L, 2L), plan.changes.map { it.id })
        assertTrue(plan.changes.all { it.text == "9" && it.label == null } && plan.adds.isEmpty() && plan.deletes.isEmpty())
        assertEquals(listOf(1L, 2L), ListPlan.of(rows, listOf(WantedEntry(3, "2", "Mobile"))).deletes)
    }

    @Test
    fun `what cannot be edited stays`() {
        val rows = listOf(row(1, "1", editable = false), row(2, "1"), row(3, "2", editable = false), row(4, " "))
        val plan = ListPlan.of(rows, listOf(WantedEntry(0, "5", "home")))
        assertEquals(listOf(2L), plan.deletes)
        assertEquals(listOf("5"), plan.adds.map { it.text })
        assertTrue(plan.changes.isEmpty())
    }

    @Test
    fun `two entries may change places`() {
        val rows = listOf(row(1, "1", "Home"), row(2, "2", "Work"))
        val plan = ListPlan.of(rows, listOf(WantedEntry(1, "2", "Work"), WantedEntry(2, "1", "Home")))
        assertEquals(listOf(1L to "2", 2L to "1"), plan.changes.map { it.id to it.text })
        assertTrue(plan.adds.isEmpty() && plan.deletes.isEmpty())
    }

    @Test
    fun `without ids the same numbers are found again`() {
        val rows = listOf(row(1, "1"), row(2, "2"))
        assertTrue(ListPlan.of(rows, listOf(WantedEntry(0, "2", "Mobile"), WantedEntry(0, "1", "Mobile"))).isEmpty)
        val other = ListPlan.of(rows, listOf(WantedEntry(0, "1", "work"), WantedEntry(0, "2", "Mobile")))
        assertEquals(listOf(1L to "work"), other.changes.map { it.id to it.label })
        assertEquals("twice the same is one", 1, ListPlan.of(emptyList(), listOf(WantedEntry(0, "1", "a"), WantedEntry(0, "1", "a"))).adds.size)
    }

    @Test
    fun `the version is of what is shown, in any order`() {
        fun version(name: String = "A", numbers: List<Pair<String, String>> = listOf("1" to "2", "3" to "4"), emails: List<Pair<String, String>> = emptyList()) = ContactCard.version(name, numbers, emails)
        assertEquals(version(), version(numbers = listOf("3" to "4", "1" to "2", "1" to "2", " " to "9")))
        val others = listOf(version("B"), version(numbers = listOf("1" to "2")), version(numbers = listOf("1" to "23", "" to "4")), version(numbers = emptyList(), emails = listOf("1" to "2", "3" to "4")), version(emails = listOf("a" to "b")))
        others.forEach { assertNotEquals(version(), it) }
        assertEquals(others.size, others.toSet().size)
    }
}
