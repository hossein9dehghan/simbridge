package dev.simbridge.link.contacts

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakeBook
import dev.simbridge.link.harness.FakeContacts
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.protocol.v1.SaveContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ContactSaverTest {
    private val time = FakeTime()
    private val phone = FakeContacts { time.now }
    private val book = FakeBook(phone)
    private val path = File(tempDir(), "saved")
    private fun saver(remembered: Int = 500) = ContactSaver(book, AtomicTextFile(path), { time.now }, remembered)
    private var saver = saver()
    private val session = FakeSession()

    private fun message(id: String = "w-1", name: String = "Ali", vararg numbers: Pair<String, String> = arrayOf("09121234567" to ""), key: String = ""): SaveContact =
        SaveContact.newBuilder().setClientId(id).setDisplayName(name).setLookupKey(key)
            .addAllNumbers(numbers.map { PhoneNumber.newBuilder().setNumber(it.first).setLabel(it.second).setNormalized("ignored").build() }).build()

    private fun send(message: SaveContact, s: FakeSession = session): Envelope {
        saver.onRequest(s.request(7) { saveContact = message })
        return s.sent.last().also { assertEquals(7, it.inReplyTo) }
    }

    private fun key(e: Envelope): String = e.also { assertTrue("${it.error.code}", it.hasContactSaved()) }.contactSaved.lookupKey
    private fun code(e: Envelope): Code = e.also { assertTrue(it.hasError()) }.error.also { assertEquals("", it.detail) }.code
    private fun people() = phone.people.values.map { p -> p.name to p.numbers.map { it.number to it.label } }

    @Test
    fun `a new contact is saved with its kinds of numbers`() {
        val e = send(message(name = " علی 🙂 ", numbers = arrayOf(" 0912 123 4567 " to "", "2" to "HOME", "3" to "Work", "4" to "main", "5" to "other", "6" to "ویلا", "۱۱۰" to "Mobile")))
        assertEquals("key-1", key(e))
        assertEquals(
            listOf("علی 🙂" to listOf("0912 123 4567" to "mobile", "2" to "home", "3" to "work", "4" to "main", "5" to "other", "6" to "ویلا", "۱۱۰" to "mobile")),
            people(),
        )
        assertEquals("what is stored has no name and no number", 1, path.readLines().size)
        assertFalse(path.readText().let { "0912" in it || "علی" in it })
    }

    @Test
    fun `a repeat makes no second contact, also after a restart and with other content`() {
        val first = key(send(message()))
        assertEquals(first, key(send(message())))
        saver = saver()
        assertEquals(first, key(send(message(name = "Somebody else"))))
        assertEquals(1, phone.count())
        assertEquals("another wish is another contact", "key-2", key(send(message(id = "w-2"))))
    }

    @Test
    fun `the key of a repeat is the one of now`() {
        key(send(message()))
        phone.change(1) { it.key = "merged" }
        assertEquals("merged", key(send(message())))
        phone.remove(1)
        assertEquals("deleted on the phone since", Code.NOT_FOUND, code(send(message())))
        assertEquals(1, book.created)
    }

    @Test
    fun `a death after the contact was made is made good by the repeat`() {
        phone.add("Ali", "09121234567") // an older one, which is not ours
        book.afterCreate = { throw Error("killed") }
        assertNotNull(runCatching { send(message()) }.exceptionOrNull())
        assertEquals(2, phone.count())
        book.afterCreate = {}
        saver = saver()
        assertEquals("key-2", key(send(message())))
        assertEquals("key-2", key(send(message())))
        assertEquals(2, phone.count())
    }

    @Test
    fun `a death before the contact was made is made good too`() {
        book.broken = true
        assertNotNull(runCatching { send(message()) }.exceptionOrNull())
        book.broken = false
        saver = saver()
        assertEquals("key-1", key(send(message())))
        assertEquals(1, phone.count())
    }

    @Test
    fun `what cannot be remembered is not made`() {
        path.mkdirs()
        File(path, "x").writeText("")
        assertNotNull(runCatching { send(message()) }.exceptionOrNull())
        assertEquals(0, phone.count())
    }

    @Test
    fun `numbers are added to a contact, and only those it has not`() {
        phone.add("Ali", "0912 123 4567", "110")
        assertEquals("key-1", key(send(message(key = "key-1", name = "ignored", numbers = arrayOf("+19121234567" to "work", "۱۱۰" to "", "021 5555 1111" to "home", "02155551111" to "work")))))
        assertEquals(listOf("Ali" to listOf("0912 123 4567" to "Mobile", "110" to "Mobile", "021 5555 1111" to "home")), people())
        assertEquals("key-1", key(send(message(key = "key-1", numbers = arrayOf("021 5555 1111" to "home")))))
        assertEquals(3, phone.people[1]!!.numbers.size)
        assertEquals(Code.NOT_FOUND, code(send(message(key = "gone"))))
        assertEquals("without a name is fine here", "key-1", key(send(message(id = "w-3", key = "key-1", name = ""))))
    }

    @Test
    fun `permissions`() {
        book.denied = true
        assertEquals(Code.PERMISSION_DENIED, code(send(message())))
        assertEquals(Code.PERMISSION_DENIED, code(send(message(key = "key-1"))))
        book.denied = false
        phone.denied = true
        assertEquals(Code.PERMISSION_DENIED, code(send(message())))
        phone.denied = false
        assertEquals("key-1", key(send(message())))
        phone.denied = true
        assertEquals("a repeat too", Code.PERMISSION_DENIED, code(send(message())))
    }

    @Test
    fun `broken rules`() {
        val wrong = listOf(
            message(id = ""), message(id = "a b"), message(id = "x".repeat(65)), message(id = "../x"), message(id = "é"),
            message(name = ""), message(name = "  "), message(name = "x".repeat(201)), message(name = "a\nb"),
            message(numbers = arrayOf()), message(numbers = Array(21) { "$it" to "" }), message(numbers = arrayOf("" to "")), message(numbers = arrayOf("+" to "")),
            message(numbers = arrayOf("abc" to "")), message(numbers = arrayOf("1".repeat(65) to "")), message(numbers = arrayOf("1\u0000" to "")),
            message(numbers = arrayOf("1" to "x".repeat(65))), message(numbers = arrayOf("1" to "a\tb")), message(key = "k".repeat(1_025)),
        )
        for (m in wrong) assertEquals(Code.INVALID_ARGUMENT, code(send(m)))
        assertEquals(0, phone.count())
        assertNull(AtomicTextFile(path).read())
        key(send(message(id = "x".repeat(64), name = "x".repeat(200), numbers = Array(20) { "$it".padEnd(64, '1') to "x".repeat(64) })))
    }

    @Test
    fun `twenty a minute and five hundred a day, for each iPhone`() {
        repeat(20) { key(send(message(id = "a$it"))) }
        assertEquals(Code.BUSY, code(send(message(id = "late"))))
        key(send(message(id = "a3"))) // a repeat is free
        key(send(message(id = "late"), FakeSession()))
        time.advance(60_000)
        key(send(message(id = "late")))
        for (i in 21 until 500) {
            time.advance(60_000)
            key(send(message(id = "a$i")))
        }
        time.advance(60_000)
        assertEquals(Code.BUSY, code(send(message(id = "b"))))
        time.advance(24 * 3_600_000)
        key(send(message(id = "b")))
    }

    @Test
    fun `the oldest are forgotten, and everything with the iPhone`() {
        saver = saver(remembered = 3)
        val other = FakeSession()
        key(send(message(id = "x"), other))
        repeat(4) { key(send(message(id = "a$it"))) }
        assertEquals(5, book.created)
        repeat(3) { key(send(message(id = "a${it + 1}"))) }
        assertEquals(5, book.created)
        key(send(message(id = "a0")))
        assertEquals("forgotten", 6, book.created)
        saver.forget(session.peerStaticKey)
        saver = saver()
        key(send(message(id = "a3")))
        assertEquals(7, book.created)
        key(send(message(id = "x"), other))
        assertEquals("not this one's", 7, book.created)
    }
}
