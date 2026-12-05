package dev.simbridge.link.harness

import dev.simbridge.link.calllog.CallLogStore
import dev.simbridge.link.contacts.CardEntry
import dev.simbridge.link.contacts.ContactBook
import dev.simbridge.link.contacts.ContactCard
import dev.simbridge.link.contacts.ContactDetails
import dev.simbridge.link.contacts.ContactSource
import dev.simbridge.link.contacts.ContactStamp
import dev.simbridge.link.contacts.EditPlan
import dev.simbridge.link.contacts.NewContact
import dev.simbridge.link.contacts.NewNumber
import dev.simbridge.link.contacts.SavedEmail
import dev.simbridge.link.contacts.SavedNumber
import dev.simbridge.protocol.v1.CallLogEntry
import java.io.ByteArrayOutputStream
import java.util.TreeMap

/** A call log with invented rows. Thread-safe. */
internal class FakeCallLog : CallLogStore {
    private val rows = ArrayList<CallLogEntry>()
    private var nextId = 1L
    var denied = false
    var broken = false

    /** Calls to the store, and the largest number of rows it was asked for. */
    var looks = 0
    var largest = 0

    @Synchronized
    fun add(type: CallLogEntry.Type, dateMs: Long, address: String = "+15550100", durationS: Int = 0, subscription: Int = 1, id: Long = nextId): Long {
        nextId = maxOf(nextId, id + 1)
        rows += CallLogEntry.newBuilder().setId(id).setType(type).setDateMs(dateMs).setAddress(address).setDurationS(durationS)
            .setSubscriptionId(subscription).build()
        return id
    }

    @Synchronized
    fun remove(id: Long) = rows.removeAll { it.id == id }

    @Synchronized
    fun count() = rows.size

    private fun check() {
        looks++
        if (denied) throw SecurityException("fake")
        if (broken) throw IllegalStateException("fake")
    }

    @Synchronized
    override fun maxId(): Long {
        check()
        return rows.maxOfOrNull { it.id } ?: 0
    }

    private fun pick(limit: Int, order: Comparator<CallLogEntry>, match: (CallLogEntry) -> Boolean): List<CallLogEntry> {
        check()
        largest = maxOf(largest, limit)
        return rows.filter(match).sortedWith(order).take(limit)
    }

    private val newest = compareByDescending<CallLogEntry> { it.dateMs }.thenByDescending { it.id }

    @Synchronized
    override fun rows(sinceMs: Long, beforeMs: Long, limit: Int) = pick(limit, newest) { it.dateMs >= sinceMs && (beforeMs == 0L || it.dateMs < beforeMs) }

    @Synchronized
    override fun rowsAt(dateMs: Long, limit: Int) = pick(limit, newest) { it.dateMs == dateMs }

    @Synchronized
    override fun after(id: Long, limit: Int) = pick(limit, compareByDescending { it.id }) { it.id > id }
}

/** Invented contacts, which behave like Android's: ids are never used again, and the lookup key can change. Thread-safe. */
internal class FakeContacts(private val wallClockMs: () -> Long = System::currentTimeMillis) : ContactSource {
    class Person(var key: String, var name: String, var numbers: List<SavedNumber>, var photo: ByteArray? = null, var updated: Long = 0) {
        var starred = false
        var emails: List<SavedEmail> = emptyList()
        var editable = true
    }

    val people = TreeMap<Long, Person>()
    private var nextId = 1L
    private var edits = 0L
    var denied = false
    var broken = false

    /** Called after so many contacts of a scan. */
    var duringScan: (Int) -> Unit = {}
    var scans = 0
    var largest = 0
    var country = "+1"

    private fun check() {
        if (denied) throw SecurityException("fake")
        if (broken) throw IllegalStateException("fake")
    }

    private fun touch(person: Person) {
        person.updated = maxOf(wallClockMs(), person.updated + 1, ++edits)
    }

    @Synchronized
    fun add(name: String, vararg numbers: String, key: String? = null): Long {
        val id = nextId++
        people[id] = Person(key ?: "key-$id", name, numbers.map { number(it, "Mobile") }).also(::touch)
        return id
    }

    private var nextRow = 1L

    /** As Android's contacts app would show it. */
    @Synchronized
    fun number(number: String, label: String) = SavedNumber(number, "", label, nextRow++, label.lowercase().takeIf { it in KINDS }.orEmpty(), label.lowercase())

    @Synchronized
    fun email(address: String, label: String) = SavedEmail(address, label, nextRow++, label.lowercase().takeIf { it in KINDS }.orEmpty(), label.lowercase())

    /** False if there is no such contact. */
    @Synchronized
    fun change(id: Long, edit: (Person) -> Unit): Boolean {
        val person = people[id] ?: return false
        edit(person)
        touch(person)
        return true
    }

    @Synchronized
    fun remove(id: Long) = people.remove(id) != null

    /** Android joins two contacts: the first stays, under a key made of both. */
    @Synchronized
    fun merge(id: Long, with: Long): Boolean {
        val (a, b) = (people[id] ?: return false) to (people[with] ?: return false)
        people.remove(with)
        a.numbers += b.numbers
        a.key = "${a.key}.${b.key}"
        touch(a)
        return true
    }

    @Synchronized
    fun newest() = people.keys.lastOrNull() ?: 0

    @Synchronized
    fun count() = people.values.count { it.numbers.isNotEmpty() }

    override fun checkPermission() {
        if (denied) throw SecurityException("fake")
    }

    override fun scan(each: (ContactStamp) -> Unit) {
        check()
        scans++
        val all = synchronized(this) { people.filterValues { it.numbers.isNotEmpty() }.map { (id, p) -> ContactStamp(id, p.key, p.updated) } }
        all.forEachIndexed { i, stamp ->
            each(stamp)
            duringScan(i + 1)
        }
    }

    @Synchronized
    override fun details(ids: List<Long>): List<ContactDetails> {
        check()
        largest = maxOf(largest, ids.size)
        return ids.mapNotNull { id -> people[id]?.let { ContactDetails(id, it.name, it.numbers, it.photo != null, it.starred, it.emails, it.editable) } }.reversed()
    }

    @Synchronized
    override fun thumbnail(id: Long): ByteArray? = people[id]?.photo

    /** National numbers begin with 0. */
    override fun e164(number: String): String? {
        val digits = number.filter(Char::isDigit)
        return if (digits.length >= 10 && digits.startsWith("0")) country + digits.drop(1) else null
    }

    companion object {
        private val KINDS = setOf("mobile", "home", "work", "main", "other")

        /** The headers of a JPEG of this size, filled up to so many bytes. No picture. */
        fun jpeg(width: Int = 96, height: Int = 96, bytes: Int = 1_000): ByteArray {
            val out = ByteArrayOutputStream()
            fun put(vararg b: Int) = b.forEach(out::write)
            put(0xFF, 0xD8, 0xFF, 0xE0, 0, 4, 1, 2, 0xFF, 0xC0, 0, 11, 8, height shr 8, height and 255, width shr 8, width and 255, 1, 1, 0x11, 0)
            put(0xFF, 0xDA, 0, 2)
            while (out.size() < bytes - 2) out.write(0x55)
            put(0xFF, 0xD9)
            return out.toByteArray()
        }
    }
}

/** Writes to [contacts]; an entry is a contact there. */
internal class FakeBook(private val contacts: FakeContacts, private val changed: () -> Unit = {}) : ContactBook {
    var denied = false
    var broken = false

    /** After the contact was made, before anybody is told. */
    var afterCreate: () -> Unit = {}
    var created = 0

    override fun checkPermission() {
        contacts.checkPermission()
        if (denied) throw SecurityException("fake")
    }

    private fun label(n: NewNumber) = n.kind?.name?.lowercase() ?: n.label

    override fun newestEntry() = contacts.newest()

    override fun find(after: Long, contact: NewContact): Long? = synchronized(contacts) {
        contacts.people.tailMap(after + 1).entries.firstOrNull { (_, p) -> p.name == contact.name && p.numbers.map { it.number }.toSet() == contact.numbers.map { it.number }.toSet() }?.key
    }

    override fun create(contact: NewContact): Long {
        if (broken) throw IllegalStateException("fake")
        val id = contacts.add(contact.name)
        contacts.change(id) { p -> p.numbers = contact.numbers.map { contacts.number(it.number, label(it)) } }
        created++
        changed()
        afterCreate()
        return id
    }

    override fun lookupKey(entry: Long): String? = synchronized(contacts) { contacts.people[entry]?.key }

    private fun id(lookupKey: String) = synchronized(contacts) { contacts.people.entries.firstOrNull { it.value.key == lookupKey }?.key }

    override fun numbers(lookupKey: String): List<SavedNumber>? = synchronized(contacts) { id(lookupKey)?.let { contacts.people[it]?.numbers } }

    override fun add(lookupKey: String, numbers: List<NewNumber>): String? {
        if (broken) throw IllegalStateException("fake")
        val id = id(lookupKey) ?: return null
        contacts.change(id) { p -> p.numbers += numbers.map { contacts.number(it.number, label(it)) } }
        changed()
        return lookupKey
    }

    override fun e164(number: String) = contacts.e164(number)

    override fun mayWrite() = !denied && !contacts.denied

    var edits = 0
    var afterEdit: () -> Unit = {}

    override fun card(lookupKey: String): ContactCard? = synchronized(contacts) {
        val p = id(lookupKey)?.let { contacts.people[it] } ?: return null
        ContactCard(p.name, p.numbers.map { CardEntry(it.id, it.number, it.label, it.kind, p.editable) }, p.emails.map { CardEntry(it.id, it.address, it.label, it.kind, p.editable) }, p.editable)
    }

    override fun edit(lookupKey: String, plan: EditPlan): String? {
        if (broken) throw IllegalStateException("fake")
        val id = id(lookupKey) ?: return null
        edits++
        contacts.change(id) { p ->
            plan.name?.let { p.name = it }
            p.numbers = p.numbers.filter { it.id !in plan.numbers.deletes }.map { n ->
                plan.numbers.changes.firstOrNull { it.id == n.id }?.let { c -> contacts.number(c.text ?: n.number, c.label ?: n.label) } ?: n
            } + plan.numbers.adds.map { contacts.number(it.text, it.label) }
            p.emails = p.emails.filter { it.id !in plan.emails.deletes }.map { e ->
                plan.emails.changes.firstOrNull { it.id == e.id }?.let { c -> contacts.email(c.text ?: e.address, c.label ?: e.label) } ?: e
            } + plan.emails.adds.map { contacts.email(it.text, it.label) }
        }
        changed()
        afterEdit()
        return lookupKey
    }

    override fun star(lookupKey: String, starred: Boolean): String? {
        if (broken) throw IllegalStateException("fake")
        val id = id(lookupKey) ?: return null
        contacts.change(id) { it.starred = starred }
        changed()
        return lookupKey
    }
}
