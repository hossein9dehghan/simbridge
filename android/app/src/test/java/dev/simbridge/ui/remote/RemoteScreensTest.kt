package dev.simbridge.ui.remote

import dev.simbridge.R
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactEmail
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsKind
import dev.simbridge.remote.sync.ContactDraft
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.text.Bidi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** What the second phone's screens decide without Android. */
class RemoteScreensTest {
    // ------------------------------------------------------------ where the user is

    @Test
    fun backClosesWhatWasOpenedThenGoesToTheFirstTab() {
        val pages = RemotePages()
        assertEquals(false, pages.canGoBack)
        pages.go(Tab.CONTACTS)
        pages.open(Place(Place.CONTACT, "a/b"))
        pages.open(Place(Place.EDIT, "a/b"))
        assertEquals(Place(Place.EDIT, "a/b"), pages.top)
        pages.back()
        pages.back()
        assertNull(pages.top)
        assertEquals(Tab.CONTACTS, pages.tab)
        pages.back()
        assertEquals(Tab.MESSAGES, pages.tab)
        assertEquals(false, pages.canGoBack)
    }

    @Test
    fun eachTabKeepsItsPlaceAndTheSameTabAgainBeginsAnew() {
        val pages = RemotePages()
        pages.show(Place(Place.THREAD, "1"))
        pages.go(Tab.CALLS)
        assertNull(pages.top)
        pages.go(Tab.MESSAGES)
        assertEquals(Place(Place.THREAD, "1"), pages.top)
        pages.go(Tab.MESSAGES)
        assertNull(pages.top)
    }

    @Test
    fun aPlaceIsNeverOpenTwice() {
        val pages = RemotePages()
        pages.open(Place(Place.THREAD, "1"))
        pages.open(Place(Place.NUMBER, "+1"))
        pages.open(Place(Place.THREAD, "1"))
        assertEquals(listOf(Place(Place.THREAD, "1")), pages.stack())
        pages.open(Place(Place.CHOOSE, "+1"))
        pages.replace(Place(Place.ADD_TO, "+1\tkey"))
        assertEquals(listOf(Place(Place.THREAD, "1"), Place(Place.ADD_TO, "+1\tkey")), pages.stack())
        pages.thread(7)
        assertEquals(listOf(Place(Place.THREAD, "7")), pages.stack())
    }

    @Test
    fun placesOutliveTheProcess() {
        for (place in listOf(Place(Place.CONTACT, "0r1-2/3.4"), Place(Place.FOUND, "12/99"), Place(Place.ADD_TO, "+1 2\tk/x"), Place(Place.NEW), Place(Place.NUMBER, "")))
            assertEquals(place, Place.of(place.toString()))
    }

    // ------------------------------------------------------------ a contact

    private val contact = Contact(
        "k", "Maya", listOf(ContactNumber("+15550100", "+15550100", "Handy", 1, "mobile"), ContactNumber("0201", "", "Büro", 2, "work")), listOf(ContactEmail("m@example.com", "Arbeit", 3, "work")), version = "v",
    )

    private fun numbers() = contact.numbers.map { EditorLine(it.row, it.number, it.label, it.kind) }
    private fun emails() = contact.emails.map { EditorLine(it.row, it.address, it.label, it.kind) }

    @Test
    fun whatWasNotTouchedStaysInItsOwnWords() {
        assertNull("nothing changed", ContactEditing.wish(contact, "Maya", numbers(), emails()))
        val lines = numbers().also { it[1].text = "0202" }
        assertEquals("work", lines[1].shown)
        val wish = ContactEditing.wish(contact, " Maya C. ", lines, emails()) as ContactDraft.Edit
        assertEquals("Maya C.", wish.name)
        assertEquals(listOf(ContactNumber("+15550100", label = "Handy", row = 1), ContactNumber("0202", label = "Büro", row = 2)), wish.numbers)
        assertEquals(listOf(ContactEmail("m@example.com", "Arbeit", 3)), wish.emails)
        assertEquals("v", wish.version)
    }

    @Test
    fun whatCannotBeSaved() {
        assertNull(ContactEditing.wish(null, "", listOf(EditorLine(0, "1", "mobile")), emptyList()))
        assertNull(ContactEditing.wish(null, "A", listOf(EditorLine(0, "x", "mobile")), emptyList()))
        assertNull(ContactEditing.wish(contact, "Maya", numbers(), listOf(EditorLine(0, "no address", "home"))))
        assertNull(ContactEditing.wish(contact, "Maya", emptyList(), emails()))
        assertEquals(ContactDraft.New("A", listOf(ContactNumber("+1 2", label = "mobile"))), ContactEditing.wish(null, "A", listOf(EditorLine(0, " +1 2 ", "mobile"), EditorLine(0, "", "home")), emptyList()))
    }

    @Test
    fun aContactThatCannotBeEditedCanGetANumber() {
        val fixed = contact.copy(version = "")
        assertEquals(ContactDraft.AddNumbers("k", listOf(ContactNumber("+2", label = "mobile"))), ContactEditing.wish(fixed, "Maya", numbers() + EditorLine(0, "+2", "mobile"), emails()))
        assertNull(ContactEditing.wish(fixed, "Other", numbers() + EditorLine(0, "+2", "mobile"), emails()))
    }

    // ------------------------------------------------------------ words

    @Test
    fun namesAndNumbers() {
        val directory = Directory(listOf(contact))
        fun name(address: String, language: String = "en") = RemoteWords.name(directory, address, Locale(language), "Unknown")
        assertEquals("Maya", name("+1 555 0100"))
        assertEquals("Unknown", name(""))
        assertEquals("MyBank", name("MyBank"))
        assertEquals(Bidi.ltr("+447700900789"), name("+447700900789"))
        assertEquals(Bidi.ltr("+۴۴۷"), name("+447", "fa"))
    }

    @Test
    fun everyStateHasItsWords() {
        val outcomes = listOf(RowSync.Outcome.Kept(1), RowSync.Outcome.Pending, RowSync.Outcome.NotConnected, RowSync.Outcome.NotAllowed, RowSync.Outcome.Changed, RowSync.Outcome.Busy, RowSync.Outcome.Failed)
        assertEquals(outcomes.size, outcomes.map(RemoteWords::deletion).toSet().size)
        assertNull(RemoteWords.deletion(RowSync.Outcome.Done))
        assertEquals(ScheduledTexts.Problem.entries.size, ScheduledTexts.Problem.entries.map(RemoteWords::schedule).toSet().size)
        assertEquals(MmsKind.entries.size, MmsKind.entries.map(RemoteWords::mms).toSet().size)
        assertEquals(CallKind.entries.size, CallKind.entries.map(RemoteWords::call).toSet().size)
        assertEquals(ContactDraft.State.entries.size, ContactDraft.State.entries.map(::draftText).toSet().size)
        assertEquals(R.string.r_needs_update, RemoteWords.schedule(ScheduledTexts.Problem.NEEDS_UPDATE))
    }

    @Test
    fun theSettingsAreOneListWithoutDoubles() {
        assertEquals(RemoteSettings.entries.size, RemoteSettings.entries.map { it.route }.toSet().size)
        assertTrue(RemoteSettings.entries.any { it.route == RemoteSettings.CONNECTION })
    }

    @Test
    fun aFileIsCalledWhatItIs() {
        fun part(name: String, type: String) = MmsAttachment(1, type, 1, name, false)
        val endings = mapOf("image/jpeg" to "jpg", "application/pdf" to "pdf")
        fun name(p: MmsAttachment) = RemoteController.fileName(p, endings::get)
        assertEquals("view.jpg", name(part("view.exe", "image/jpeg")))
        assertEquals("photo.jpg", name(part("", "IMAGE/JPEG")))
        assertEquals("a.zip", name(part("a.zip", "application/x-unknown")))
        assertEquals("file", name(part("...", "x/y")))
        assertTrue('/' !in name(part("/../etc/passwd", "application/pdf")))
    }

    // ------------------------------------------------------------ later

    @Test
    fun timesThatAreOftenMeant() {
        val zone: ZoneId = ZoneOffset.UTC
        fun ms(text: String) = LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(listOf("2026-11-26T18:40", "2026-11-26T20:00", "2026-11-27T08:00", "2026-11-27T20:00").map(::ms), Later.choices(ms("2026-11-26T17:40"), zone))
        assertEquals("the evening is too near", listOf("2026-11-26T20:00", "2026-11-27T08:00", "2026-11-27T20:00").map(::ms), Later.choices(ms("2026-11-26T19:00"), zone))
        assertEquals(listOf("2026-11-27T00:35", "2026-11-27T08:00", "2026-11-27T20:00").map(::ms), Later.choices(ms("2026-11-26T23:31"), zone))
    }

    @Test
    fun whereTheWordsAreInALongText() {
        assertEquals("short text", excerpt("short\ntext", "text"))
        val long = "x".repeat(100) + " needle " + "y".repeat(50)
        assertTrue(excerpt(long, "needle").startsWith("…"))
        assertTrue("needle" in excerpt(long, "NEEDLE").take(60))
    }
}
