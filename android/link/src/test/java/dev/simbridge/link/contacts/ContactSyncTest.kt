package dev.simbridge.link.contacts

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.harness.FakeContacts
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Contact
import dev.simbridge.protocol.v1.ContactsPage
import dev.simbridge.protocol.v1.ContactsSyncRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

class ContactSyncTest {
    private val time = FakeTime()
    private val phone = FakeContacts { time.now }
    private val path = File(tempDir(), "contacts")
    private val marks = MapWatermarks()
    private var epochs = 0x1234L
    private var pairedLeft = true
    private fun sync(limits: ContactSync.Limits = ContactSync.Limits()) =
        ContactSync(phone, AtomicTextFile(path), marks, { time.now }, time::later, { epochs++ }, { pairedLeft }, limits)

    private var sync = sync()
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
    private val key = ip.peerStaticKey
    private val peer = peerTag(key)

    private fun ask(token: String = "", s: FakeSession = ip): Envelope {
        sync.onRequest(s.request(77) { contactsSyncRequest = ContactsSyncRequest.newBuilder().setSinceToken(token).build() })
        return s.sent.last().also { assertEquals(77, it.inReplyTo) }
    }

    private fun page(token: String = "", s: FakeSession = ip): ContactsPage = ask(token, s).also { assertTrue("${it.error}", it.hasContactsPage()) }.contactsPage

    /** All pages from [token] on, as the iPhone asks for them. */
    private fun pull(token: String = "", s: FakeSession = ip): List<ContactsPage> {
        val out = ArrayList<ContactsPage>()
        var next = token
        do {
            val p = page(next, s)
            out += p
            next = p.nextToken
        } while (p.hasMore)
        return out
    }

    private fun ContactsPage.text() = contactsList.map { if (it.deleted) "-${it.lookupKey}" else it.displayName }
    private fun FakeSession.pushed() = sent.filter { it.hasContactsPage() && it.inReplyTo == 0L }
    private fun open(s: FakeSession = ip) = sync.onActiveChanged(key, s)

    private fun close(s: FakeSession, next: FakeSession? = null) {
        s.isOpen = false
        sync.onClosed(s)
        sync.onActiveChanged(key, next)
    }

    private fun changed(wait: Long = 70_000) {
        sync.onChanged()
        time.advance(wait)
    }

    // ------------------------------------------------------------ pull

    @Test
    fun `a full sync has everyone with a number`() {
        phone.add("Ali", "0912 123 4567", "(021) 8888 1234")
        phone.add("Nobody")
        phone.change(phone.add("علی 🙂 é", "110")) { it.photo = FakeContacts.jpeg(bytes = 500) }
        val p = page()
        assertFalse(p.hasMore)
        assertEquals(listOf("Ali", "علی 🙂 é"), p.text())
        val ali = p.getContacts(0)
        assertEquals("key-1", ali.lookupKey)
        assertEquals(listOf("0912 123 4567" to "+19121234567", "(021) 8888 1234" to "+12188881234"), ali.numbersList.map { it.number to it.normalized })
        assertEquals("Mobile", ali.getNumbers(0).label)
        assertTrue(ali.thumbnailJpeg.isEmpty && !ali.deleted)
        assertEquals(500, p.getContacts(1).thumbnailJpeg.size())
        assertEquals("110", p.getContacts(1).getNumbers(0).normalized)
        assertEquals("what arrives is what was sent", p, ContactsPage.parseFrom(p.toByteArray()))
    }

    @Test
    fun `nobody is a page with a token`() {
        val p = page()
        assertEquals(0, p.contactsCount)
        assertFalse(p.hasMore)
        phone.add("Ali", "1")
        time.advance(20_000)
        sync.onChanged()
        assertEquals(listOf("Ali"), page(p.nextToken).text())
    }

    @Test
    fun `pages have at most 60 contacts and every token continues`() {
        repeat(150) { phone.add("n$it", "+1555000$it") }
        val pages = pull()
        assertEquals(listOf(60, 60, 30), pages.map { it.contactsCount })
        assertEquals(listOf(true, true, false), pages.map { it.hasMore })
        assertEquals((0 until 150).map { "n$it" }, pages.flatMap { it.text() })
        assertEquals("never more at a time", 20, phone.largest)
        assertEquals("one look for all pages", 1, phone.scans)
        sync = sync() // a restart in the middle of it
        assertEquals(pages[1], page(pages[0].nextToken))
        assertEquals(emptyList<String>(), page(pages[2].nextToken).text())
        assertEquals(pages[2].nextToken, page(pages[2].nextToken).nextToken)
    }

    @Test
    fun `exactly 60 are one page`() {
        repeat(60) { phone.add("n$it", "1") }
        assertEquals(listOf(60 to false), pull().map { it.contactsCount to it.hasMore })
    }

    @Test
    fun `pages with photos stay below 48 KiB, and on Bluetooth below 12`() {
        repeat(40) { i -> phone.change(phone.add("n$i", "+1555$i")) { it.photo = FakeContacts.jpeg(bytes = 6_144) } }
        val large = pull()
        assertTrue("${large.map { it.serializedSize }}", large.all { it.serializedSize <= 48 * 1024 })
        assertEquals(7, large[0].contactsCount)
        val small = pull(s = ble)
        assertTrue("${small.map { it.serializedSize }}", small.all { it.serializedSize <= 12 * 1024 && it.contactsCount == 1 })
        for (pages in listOf(large, small)) assertEquals((0 until 40).map { "n$it" }, pages.flatMap { it.text() })
    }

    @Test
    fun `the biggest contact there can be is still sent`() {
        val id = phone.add("ی".repeat(5_000), *Array(100) { "5".repeat(90) + it })
        phone.change(id) { p ->
            p.numbers = List(100) { SavedNumber("۵".repeat(90) + it, "", "ب".repeat(500) + it) }
            p.photo = FakeContacts.jpeg(bytes = 6_144)
        }
        phone.add("after", "1")
        val pages = pull(s = ble)
        assertEquals(listOf(1, 1), pages.map { it.contactsCount })
        val c = pages[0].getContacts(0)
        assertEquals(ContactSync.MAX_NAME, c.displayName.length)
        assertEquals("they are the same when cut, but were not", ContactSync.MAX_NUMBERS, c.numbersCount)
        assertTrue(c.numbersList.all { it.number.length == 64 && it.label.length == 64 })
        assertTrue("${c.serializedSize}", c.serializedSize < 20_000)
    }

    @Test
    fun `names and numbers are cut between characters, and a repeated number is sent once`() {
        assertEquals("ab", ContactSync.clip("ab", 2))
        assertEquals("a", ContactSync.clip("a🙂", 2))
        assertEquals("a🙂", ContactSync.clip("a🙂b", 3))
        val id = phone.add("x", "1234567", "1234567", " ", "1234567")
        phone.change(id) { it.numbers += SavedNumber("1234567", "", "Work") }
        assertEquals(listOf("Mobile", "Work"), page().getContacts(0).numbersList.map { it.label })
    }

    @Test
    fun `a name that is not valid text does no harm`() {
        phone.add("a\uD800b\u0000", "1")
        val p = page()
        assertEquals(p.contactsCount, ContactsPage.parseFrom(p.toByteArray()).contactsCount)
    }

    @Test
    fun `photos that are too large are left out`() {
        val photos = listOf(FakeContacts.jpeg(bytes = 6_145), FakeContacts.jpeg(width = 97), ByteArray(100))
        for (photo in photos) phone.change(phone.add("x", "1")) { it.photo = photo }
        assertTrue(page().contactsList.let { c -> c.size == 3 && c.all { it.thumbnailJpeg.isEmpty } })
    }

    @Test
    fun `afterwards only changes come, with tombstones`() {
        val (a, b, c) = listOf(phone.add("a", "1"), phone.add("b", "2"), phone.add("c", "3"))
        val d = phone.add("d", "4")
        val token = pull().last().nextToken
        time.advance(20_000)
        phone.change(a) { it.name = "A" }
        phone.remove(b)
        phone.change(c) { it.numbers = emptyList() }
        phone.add("e", "5")
        sync.onChanged()
        val p = page(token)
        assertEquals(listOf("-key-2", "-key-3", "A", "e"), p.text())
        assertTrue(p.contactsList.filter { it.deleted }.all { it.displayName.isEmpty() && it.numbersCount == 0 })
        assertEquals(emptyList<String>(), page(p.nextToken).text())
        assertEquals("a new iPhone sees no tombstones", listOf("A", "d", "e"), page().text().sorted())
        assertTrue(d > 0)
    }

    @Test
    fun `a merge is a new key and two tombstones, a key that comes back is a contact`() {
        val (a, b) = phone.add("a", "1") to phone.add("b", "2")
        val token = pull().last().nextToken
        time.advance(20_000)
        phone.merge(a, b)
        sync.onChanged()
        val p = page(token)
        assertEquals(listOf("-key-1", "-key-2"), p.text().take(2))
        assertEquals("key-1.key-2", p.getContacts(2).lookupKey)
        assertEquals(listOf("1", "2"), p.getContacts(2).numbersList.map { it.number })
        time.advance(20_000)
        phone.change(a) { it.key = "key-1" }
        phone.add("b", "2", key = "key-2")
        sync.onChanged()
        assertEquals(listOf("-key-1.key-2", "a", "b"), page(p.nextToken).text())
    }

    @Test
    fun `a token of somebody else, or too old, is refused`() {
        repeat(3) { phone.add("n$it", "1") }
        val token = pull().last().nextToken
        val bad = listOf("x", "1", "$token ", " $token", token + "0", token.dropLast(1) + "4", token.dropLast(1) + "-1", "2" + token.drop(1), token.replace("1234", "1235"), "1.1234.", "1.1234.+3", "1.1234.03", "ی", "1".repeat(10_000))
        for (t in bad) {
            assertEquals(t, Error.Code.INVALID_ARGUMENT, ask(t).error.code)
        }
        assertEquals(listOf("n1", "n2"), page(token.dropLast(1) + "1").text())
        path.writeText("damaged")
        sync = sync()
        assertEquals(Error.Code.INVALID_ARGUMENT, ask(token).error.code)
        assertNotEquals(token, pull().last().nextToken)
    }

    @Test
    fun `tombstones that were forgotten make an old token useless`() {
        sync = sync(ContactSync.Limits(maxTombstones = 2))
        val ids = (1..5).map { phone.add("n$it", "1") }
        val token = pull().last().nextToken
        for (id in ids.take(3)) {
            phone.remove(id)
            time.advance(20_000)
            sync.onChanged()
            assertTrue(ask(token).let { if (id == ids[2]) it.error.code == Error.Code.INVALID_ARGUMENT else it.hasContactsPage() })
        }
        assertEquals(listOf("n4", "n5"), page().text())
    }

    @Test
    fun `without the permission requests are refused, and nothing is forgotten`() {
        phone.add("a", "1")
        val token = pull().last().nextToken
        phone.denied = true
        sync.onChanged()
        time.advance(20_000)
        for (t in listOf("", token)) assertEquals(Error.Code.PERMISSION_DENIED, ask(t).error.code)
        phone.denied = false
        page(token)
        phone.denied = true
        assertEquals("also when there would be nothing to read", Error.Code.PERMISSION_DENIED, ask(token).error.code)
        phone.denied = false
        assertEquals(emptyList<String>(), page(token).text())
        sync = sync()
        phone.denied = true
        assertEquals(Error.Code.PERMISSION_DENIED, ask(token).error.code)
    }

    @Test
    fun `contacts that cannot be read are not deleted contacts`() {
        repeat(3) { phone.add("n$it", "1") }
        val token = pull().last().nextToken
        time.advance(20_000)
        sync.onChanged()
        phone.change(3) { it.name = "N" }
        phone.duringScan = { if (it == 2) error("provider gone") }
        try {
            ask(token)
        } catch (_: IllegalStateException) {
            // PhoneSync answers INTERNAL
        }
        phone.duringScan = {}
        assertEquals(listOf("N"), page(token).text())
    }

    @Test
    fun `a disk that cannot be written gives no tokens`() {
        phone.add("a", "1")
        File(path.path + ".tmp").mkdirs() // the write fails
        var failed = false
        try {
            ask()
        } catch (_: java.io.IOException) {
            failed = true
        }
        assertTrue(failed && ip.sent.isEmpty())
        File(path.path + ".tmp").delete()
        assertEquals(listOf("a"), page().text())
    }

    @Test
    fun `a contact that disappears between two pages becomes a tombstone`() {
        val ids = (1..70).map { phone.add("n$it", "1") }
        open()
        time.advance(10_000)
        assertEquals(0, time.waiting)
        val first = page()
        phone.remove(ids[64])
        val second = page(first.nextToken)
        assertEquals(9, second.contactsCount)
        assertFalse(second.hasMore)
        time.advance(130_000) // without any news from Android
        assertEquals(listOf("-key-65"), ip.pushed().last().contactsPage.text())
    }

    @Test
    fun `a change during the scan is seen the next time`() {
        val id = phone.add("a", "1")
        phone.add("b", "2")
        phone.duringScan = {
            phone.duringScan = {}
            phone.change(id) { it.name = "A" }
            sync.onChanged()
        }
        val token = page().nextToken
        time.advance(20_000)
        assertEquals(listOf("A"), page(token).text())
    }

    @Test
    fun `requests do not make the phone look all the time`() {
        phone.add("a", "1")
        val token = page().nextToken
        repeat(50) {
            sync.onChanged()
            page(token)
            time.advance(1_000)
        }
        assertEquals(5, phone.scans)
        time.advance(20_000)
        repeat(50) { page(token) }
        assertEquals("the last change", 6, phone.scans)
        time.advance(3_600_000)
        page(token)
        assertEquals("Android may have forgotten to say so", 7, phone.scans)
    }

    // ------------------------------------------------------------ push

    private fun synced(n: Int = 2): String {
        repeat(n) { phone.add("n$it", "1") }
        open()
        return pull().last().nextToken
    }

    @Test
    fun `changes are pushed with a token to go on from`() {
        synced()
        changed()
        assertEquals("nothing changed", 0, ip.pushed().size)
        phone.remove(1)
        phone.change(2) { it.name = "B" }
        changed()
        val push = ip.pushed().single()
        assertEquals(listOf("-key-1", "B"), push.contactsPage.text())
        assertFalse(push.contactsPage.hasMore)
        assertEquals(emptyList<String>(), page(push.contactsPage.nextToken).text())
    }

    @Test
    fun `at most one push a minute, and as few looks`() {
        synced()
        val began = time.now
        val at = ArrayList<Long>()
        var seen = 0
        val scans = phone.scans
        repeat(600) {
            phone.change(1) { p -> p.name = "n$it" }
            changed(1_000)
            if (ip.pushed().size > seen) at += time.now.also { seen = ip.pushed().size }
        }
        assertTrue("$at", at.size in 8..10)
        assertTrue("$at", (listOf(began) + at).zipWithNext().all { (a, b) -> b - a >= 60_000 })
        assertTrue("${phone.scans - scans}", phone.scans - scans <= 10)
        time.advance(120_000)
        assertEquals("the last change arrives", "n599", ip.pushed().last().contactsPage.getContacts(0).displayName)
    }

    @Test
    fun `changes that mean nothing to the iPhone cost one look a minute`() {
        synced()
        val scans = phone.scans
        val ran = time.ran
        repeat(600) {
            changed(1_000)
            assertTrue(time.waiting <= 1)
        }
        assertTrue("${phone.scans - scans}", phone.scans - scans in 8..10)
        assertTrue("${time.ran - ran}", time.ran - ran <= 12)
        assertEquals(0, ip.pushed().size)
    }

    @Test
    fun `a push keeps its distance from a pull that came in between`() {
        val other = FakeSession()
        synced()
        repeat(130) { phone.add("m$it", "1") }
        changed(61_000) // pushed; the next is planned
        time.advance(50_000)
        pull(ip.pushed().single().contactsPage.nextToken)
        phone.add("late", "1")
        sync.onChanged()
        page(s = other) // the phone was looked at
        time.advance(58_000)
        assertEquals(1, ip.pushed().size)
        time.advance(3_000)
        assertEquals(listOf("late"), ip.pushed().last().contactsPage.text())
    }

    @Test
    fun `a damaged index ends the pushes until the iPhone starts over`() {
        val token = synced()
        page(token)
        path.writeText("damaged")
        sync = sync()
        open(ble)
        phone.add("b", "1")
        changed(300_000)
        assertEquals(0, ble.pushed().size)
        assertEquals(Error.Code.INVALID_ARGUMENT, ask(token, ble).error.code)
        assertEquals(listOf("n0", "n1", "b"), page(s = ble).text())
    }

    @Test
    fun `a single edit arrives after a few seconds`() {
        synced()
        time.advance(600_000)
        phone.change(1) { it.name = "A" }
        changed(5_000)
        assertEquals(1, ip.pushed().size)
        assertEquals(0, time.waiting)
    }

    @Test
    fun `many changes come in pages, a minute apart`() {
        synced()
        repeat(130) { phone.add("m$it", "1") }
        changed(65_000)
        assertEquals(listOf(60 to true), ip.pushed().map { it.contactsPage.contactsCount to it.contactsPage.hasMore })
        time.advance(120_000)
        assertEquals(listOf(60, 60, 10), ip.pushed().map { it.contactsPage.contactsCount })
        assertEquals((0 until 130).map { "m$it" }, ip.pushed().flatMap { it.contactsPage.text() })
    }

    @Test
    fun `the iPhone may also ask for the rest of a push`() {
        synced()
        repeat(130) { phone.add("m$it", "1") }
        changed(65_000)
        val rest = pull(ip.pushed().single().contactsPage.nextToken)
        assertEquals(listOf(60, 10), rest.map { it.contactsCount })
        time.advance(300_000)
        assertEquals("it has them", 1, ip.pushed().size)
    }

    @Test
    fun `nothing is pushed to a phone that never asked, or is in the middle of a pull`() {
        repeat(130) { phone.add("n$it", "1") }
        open()
        changed(300_000)
        assertEquals(0, ip.pushed().size)
        assertEquals("not even looked for", 0, phone.scans)
        val first = page()
        phone.add("late", "1")
        changed(300_000)
        assertEquals(0, ip.pushed().size)
        assertEquals(listOf("late"), pull(first.nextToken).last().text().takeLast(1))
    }

    @Test
    fun `the next session goes on where the iPhone certainly is`() {
        val token = synced()
        page(token) // the next day, say
        phone.change(1) { it.name = "A" }
        changed()
        assertEquals(listOf("A"), ip.pushed().single().contactsPage.text())
        close(ip, ble) // not acknowledged
        time.advance(70_000)
        assertEquals(listOf("A"), ble.pushed().single().contactsPage.text())
        assertTrue(sync.onResponse(ble, ble.ackFor(ble.pushed().single())))
        assertFalse(sync.onResponse(ble, ble.ackFor(ble.pushed().single())))
        val third = FakeSession(TransportKind.TCP, key)
        close(ble, third)
        time.advance(70_000)
        assertEquals("acknowledged", 0, third.pushed().size)
        close(third)
        phone.change(2) { it.name = "B" }
        sync = sync() // the process died, and Android's news with it
        val fourth = FakeSession(TransportKind.TCP, key)
        open(fourth)
        time.advance(70_000)
        assertEquals(listOf("B"), fourth.pushed().single().contactsPage.text())
    }

    @Test
    fun `the page of a pull that may have been lost is sent again`() {
        synced()
        close(ip, ble)
        time.advance(70_000)
        assertEquals(listOf("n0", "n1"), ble.pushed().single().contactsPage.text())
    }

    /** Not acknowledged is not the same as not received: the iPhone may have what is deleted now. */
    @Test
    fun `pushes from the very beginning have tombstones`() {
        open()
        page()
        phone.add("a", "1")
        changed()
        assertEquals(listOf("a"), ip.pushed().single().contactsPage.text())
        close(ip, ble)
        phone.remove(1)
        phone.add("b", "1")
        changed()
        assertEquals(listOf("-key-1", "b"), ble.pushed().single().contactsPage.text())
    }

    @Test
    fun `nothing is pushed over tombstones that were forgotten`() {
        sync = sync(ContactSync.Limits(maxTombstones = 1))
        synced(4)
        for (id in 1L..2L) {
            phone.remove(id)
            changed()
        }
        assertEquals(2, ip.pushed().size)
        close(ip, ble)
        phone.add("b", "1")
        changed()
        assertEquals(0, ble.pushed().size)
        assertEquals(listOf("n2", "n3", "b"), page(s = ble).text())
    }

    @Test
    fun `a refused push stops them until the iPhone asks again`() {
        val token = synced()
        phone.change(1) { it.name = "A" }
        changed()
        val refusal = Envelope.newBuilder().setRequestId(1).setInReplyTo(ip.pushed().single().requestId).setError(Error.getDefaultInstance()).build()
        assertTrue(sync.onResponse(ip, refusal))
        phone.change(2) { it.name = "B" }
        changed(300_000)
        assertEquals(1, ip.pushed().size)
        assertEquals(listOf("A", "B"), page(token).text())
        phone.change(2) { it.name = "C" }
        changed()
        assertEquals(listOf("C"), ip.pushed().last().contactsPage.text())
    }

    @Test
    fun `pushes are silent without the permission`() {
        synced()
        phone.denied = true
        phone.change(1) { it.name = "A" }
        changed()
        assertEquals(0, ip.pushed().size)
        phone.denied = false
        changed()
        assertEquals(1, ip.pushed().size)
    }

    @Test
    fun `pairing again starts over, and after the last one nothing is left`() {
        synced()
        assertTrue(path.exists() && marks.map.isNotEmpty())
        sync.onPaired(key)
        phone.change(1) { it.name = "A" }
        changed()
        assertEquals("it knows nothing yet", 0, ip.pushed().size)
        pull()
        sync.onUnpaired(key)
        assertTrue(marks.map.isEmpty())
        assertTrue("another iPhone needs it", path.exists())
        pairedLeft = false
        sync.onUnpaired(key)
        assertFalse(path.exists())
        val before = epochs
        pairedLeft = true
        assertEquals(listOf("A", "n1"), page().text().sorted())
        assertEquals("another epoch", before + 1, epochs)
    }

    @Test
    fun `two iPhones are told separately`() {
        synced()
        val other = FakeSession()
        sync.onActiveChanged(other.peerStaticKey, other)
        pull(s = other)
        phone.change(1) { it.name = "A" }
        changed()
        assertEquals(1 to 1, ip.pushed().size to other.pushed().size)
        assertFalse(sync.onResponse(other, ip.ackFor(ip.pushed().single()).toBuilder().setInReplyTo(99_999).build()))
        assertNull(marks.map[peerTag(FakeSession().peerStaticKey)])
    }

    /** An iPhone that applies everything it gets, loses sessions and asks when it likes, ends with what the phone has. */
    @Test
    fun `random histories converge`() {
        val random = Random(4)
        repeat(40) { round ->
            path.delete()
            marks.map.clear()
            sync = sync(ContactSync.Limits(maxContacts = 3))
            val book = HashMap<String, Contact>()
            var token = ""
            var session = FakeSession(TransportKind.TCP, key)
            open(session)
            fun store(p: ContactsPage) {
                for (c in p.contactsList) if (c.deleted) book.remove(c.lookupKey) else book[c.lookupKey] = c
                token = p.nextToken
            }
            fun receive() {
                for (e in session.take()) if (e.hasContactsPage() && (e.inReplyTo != 0L || token.isNotEmpty())) {
                    store(e.contactsPage)
                    if (e.inReplyTo == 0L && random.nextBoolean()) sync.onResponse(session, session.ackFor(e))
                }
            }
            repeat(60) {
                when (random.nextInt(8)) {
                    0, 1 -> phone.add("n$it", "1").also { sync.onChanged() }
                    2 -> phone.people.keys.randomOrNull()?.let { id -> phone.remove(id) }.also { sync.onChanged() }
                    3 -> phone.people.keys.randomOrNull()?.let { id -> phone.change(id) { p -> p.name = "c$it" } }.also { sync.onChanged() }
                    4 -> if (phone.people.size > 1) phone.merge(phone.people.firstKey(), phone.people.lastKey()).also { sync.onChanged() }
                    5 -> {
                        session.request(77) { contactsSyncRequest = ContactsSyncRequest.newBuilder().setSinceToken(token).build() }.let(sync::onRequest)
                        receive()
                    }
                    6 -> { // lost, with what was on its way
                        val next = FakeSession(TransportKind.TCP, key)
                        val restart = random.nextInt(4) == 0
                        close(session, if (restart) null else next)
                        session = next
                        if (restart) {
                            sync = sync(ContactSync.Limits(maxContacts = 3))
                            open(session)
                        }
                    }
                    else -> {
                        time.advance(70_000)
                        receive()
                    }
                }
            }
            sync.onChanged()
            time.advance(20_000)
            receive()
            do {
                val r = session.request(77) { contactsSyncRequest = ContactsSyncRequest.newBuilder().setSinceToken(token).build() }
                sync.onRequest(r)
                val p = session.take().last().contactsPage
                store(p)
            } while (p.hasMore)
            assertEquals("round $round", phone.people.values.map { it.key to it.name }.toSet(), book.map { it.key to it.value.displayName }.toSet())
        }
    }

    private fun <T> Collection<T>.randomOrNull(): T? = if (isEmpty()) null else elementAt(size / 2)
}
