package dev.simbridge.link.contacts

import android.Manifest
import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.AggregationExceptions
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts

/** Writes the system contacts. An "entry" is a raw contact. Nothing is ever changed or deleted but what [edit] is told. */
internal class AndroidContactBook(private val context: Context, private val source: AndroidContactSource) : ContactBook {
    private val resolver: ContentResolver = context.contentResolver

    override fun checkPermission() {
        for (p in listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)) {
            if (context.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) throw SecurityException(p)
        }
    }

    override fun e164(number: String) = source.e164(number)

    override fun newestEntry(): Long =
        query(RawContacts.CONTENT_URI, arrayOf(RawContacts._ID), null, emptyArray(), "${RawContacts._ID} DESC") { if (it.moveToNext()) it.getLong(0) else 0L }

    override fun find(after: Long, contact: NewContact): Long? {
        val candidates = query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts._ID),
            "${RawContacts._ID} > ? AND ${RawContacts.DELETED} = 0 AND ${RawContacts.DISPLAY_NAME_PRIMARY} = ?", arrayOf(after.toString(), contact.name), RawContacts._ID,
        ) { c -> generateSequence { if (c.moveToNext()) c.getLong(0) else null }.toList() }
        val wanted = contact.numbers.map { it.number }.toSet()
        return candidates.firstOrNull { id ->
            wanted == query(
                Data.CONTENT_URI, arrayOf(Phone.NUMBER), "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), Phone.CONTENT_ITEM_TYPE), null,
            ) { c -> generateSequence { if (c.moveToNext()) c.getString(0).orEmpty() else null }.toSet() }
        }
    }

    override fun create(contact: NewContact): Long {
        checkPermission()
        return insert(contact.name, contact.numbers, emptyList())
    }

    /** One transaction: the entry, its name and its numbers. */
    private fun insert(name: String, numbers: List<NewNumber>, with: List<Long>): Long {
        val account = defaultAccount()
        val operations = ArrayList<ContentProviderOperation>()
        operations += ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
            .withValue(RawContacts.ACCOUNT_TYPE, account?.type).withValue(RawContacts.ACCOUNT_NAME, account?.name).build()
        if (name.isNotEmpty()) {
            operations += ContentProviderOperation.newInsert(Data.CONTENT_URI).withValueBackReference(Data.RAW_CONTACT_ID, 0)
                .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, name).build()
        }
        for (n in numbers) operations += number(n).withValueBackReference(Data.RAW_CONTACT_ID, 0).build()
        for (other in with) {
            operations += ContentProviderOperation.newUpdate(AggregationExceptions.CONTENT_URI)
                .withValue(AggregationExceptions.TYPE, AggregationExceptions.TYPE_KEEP_TOGETHER)
                .withValue(AggregationExceptions.RAW_CONTACT_ID1, other).withValueBackReference(AggregationExceptions.RAW_CONTACT_ID2, 0).build()
        }
        val made = resolver.applyBatch(ContactsContract.AUTHORITY, operations).firstOrNull()?.uri ?: throw IllegalStateException("not saved")
        return ContentUris.parseId(made)
    }

    private fun number(n: NewNumber) = ContentProviderOperation.newInsert(Data.CONTENT_URI)
        .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, n.number)
        .withValue(
            Phone.TYPE,
            when (n.kind) {
                NewNumber.Kind.MOBILE -> Phone.TYPE_MOBILE
                NewNumber.Kind.HOME -> Phone.TYPE_HOME
                NewNumber.Kind.WORK -> Phone.TYPE_WORK
                NewNumber.Kind.MAIN -> Phone.TYPE_MAIN
                NewNumber.Kind.OTHER -> Phone.TYPE_OTHER
                null -> Phone.TYPE_CUSTOM
            },
        ).withValue(Phone.LABEL, n.label.takeIf { n.kind == null })

    /** What the user set in the contacts app; null is the phone itself, also where Android does not tell. */
    private fun defaultAccount(): Account? =
        if (Build.VERSION.SDK_INT >= 33) runCatching { ContactsContract.Settings.getDefaultAccount(resolver) }.getOrNull() else null

    override fun lookupKey(entry: Long): String? {
        val contact = query(RawContacts.CONTENT_URI, arrayOf(RawContacts.CONTACT_ID), "${RawContacts._ID} = ? AND ${RawContacts.DELETED} = 0", arrayOf(entry.toString()), null) { c ->
            if (c.moveToNext() && !c.isNull(0)) c.getLong(0) else null
        } ?: return null
        return query(ContentUris.withAppendedId(Contacts.CONTENT_URI, contact), arrayOf(Contacts.LOOKUP_KEY), null, emptyArray(), null) { if (it.moveToNext()) it.getString(0) else null }
    }

    private fun contactId(lookupKey: String): Long? {
        checkPermission()
        val found = Contacts.lookupContact(resolver, Uri.withAppendedPath(Contacts.CONTENT_LOOKUP_URI, Uri.encode(lookupKey))) ?: return null
        return ContentUris.parseId(found)
    }

    override fun numbers(lookupKey: String): List<SavedNumber>? {
        val id = contactId(lookupKey) ?: return null
        return query(Phone.CONTENT_URI, arrayOf(Phone.NUMBER, Phone.NORMALIZED_NUMBER), "${Phone.CONTACT_ID} = ?", arrayOf(id.toString()), null) { c ->
            generateSequence { if (c.moveToNext()) SavedNumber(c.getString(0).orEmpty(), c.getString(1).orEmpty(), "") else null }.toList()
        }
    }

    private class Entry(val id: Long, val type: String?, val name: String?)

    /**
     * Into the entry that the phone's own contacts app would use: one of the default account, else one on the phone, else a
     * new entry that Android is told to keep together with the contact. Other accounts may be read-only or drop what they do not know.
     */
    override fun add(lookupKey: String, numbers: List<NewNumber>): String? {
        val id = contactId(lookupKey) ?: return null
        val entries = query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.ACCOUNT_TYPE, RawContacts.ACCOUNT_NAME),
            "${RawContacts.CONTACT_ID} = ? AND ${RawContacts.DELETED} = 0", arrayOf(id.toString()), RawContacts._ID,
        ) { c -> generateSequence { if (c.moveToNext()) Entry(c.getLong(0), c.getString(1), c.getString(2)) else null }.toList() }
        val first = entries.firstOrNull() ?: return null
        val account = defaultAccount()
        val into = entries.firstOrNull { it.type == account?.type && it.name == account?.name } ?: entries.firstOrNull { it.type == null }
        if (into == null) {
            val name = query(Contacts.CONTENT_URI, arrayOf(Contacts.DISPLAY_NAME_PRIMARY), "${Contacts._ID} = ?", arrayOf(id.toString()), null) { if (it.moveToNext()) it.getString(0) else null }
            return lookupKey(insert(name.orEmpty(), numbers, entries.map { it.id }))
        }
        resolver.applyBatch(ContactsContract.AUTHORITY, numbers.mapTo(ArrayList()) { number(it).withValue(Data.RAW_CONTACT_ID, into.id).build() })
        return lookupKey(first.id)
    }

    // ------------------------------------------------------------ editing

    override fun mayWrite() = try {
        checkPermission()
        true
    } catch (_: SecurityException) {
        false
    }

    private class Place(val id: Long, val type: String?, val name: String?, val editable: Boolean)

    private fun places(contact: Long): List<Place> {
        val accounts = AndroidAccounts.read()
        return query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.ACCOUNT_TYPE, RawContacts.ACCOUNT_NAME, RawContacts.RAW_CONTACT_IS_READ_ONLY),
            "${RawContacts.CONTACT_ID} = ? AND ${RawContacts.DELETED} = 0", arrayOf(contact.toString()), RawContacts._ID,
        ) { c -> generateSequence { if (c.moveToNext()) Place(c.getLong(0), c.getString(1), c.getString(2), accounts.mayEdit(c.getString(1), c.getInt(3) != 0)) else null }.toList() }
    }

    override fun card(lookupKey: String): ContactCard? {
        val id = contactId(lookupKey) ?: return null
        val places = places(id).associateBy { it.id }
        val name = query(ContentUris.withAppendedId(Contacts.CONTENT_URI, id), arrayOf(Contacts.DISPLAY_NAME_PRIMARY), null, emptyArray(), null) { if (it.moveToNext()) it.getString(0) else null } ?: return null
        fun entries(type: String, label: (Int, String?) -> String): List<CardEntry> = query(
            Data.CONTENT_URI, arrayOf(Data._ID, Data.DATA1, Data.DATA2, Data.DATA3, Data.RAW_CONTACT_ID, Data.IS_READ_ONLY),
            "${Data.CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), type), Data._ID,
        ) { c ->
            generateSequence {
                if (!c.moveToNext()) return@generateSequence null
                CardEntry(
                    c.getLong(0), c.getString(1).orEmpty(), label(c.getInt(2), c.getString(3)), ContactKinds.kind(c.getInt(2), c.getString(3)),
                    editable = c.getInt(5) == 0 && places[c.getLong(4)]?.editable == true,
                )
            }.toList()
        }
        return ContactCard(name, entries(Phone.CONTENT_ITEM_TYPE, source::phoneLabel), entries(Email.CONTENT_ITEM_TYPE, source::emailLabel), places.values.any { it.editable })
    }

    /** One transaction. Every change expects its row to be there still. */
    override fun edit(lookupKey: String, plan: EditPlan): String? {
        val id = contactId(lookupKey) ?: return null
        val places = places(id)
        val mine = places.filter { it.editable }
        val account = defaultAccount()
        val into = mine.firstOrNull { it.type == account?.type && it.name == account?.name } ?: mine.firstOrNull { it.type == null } ?: mine.firstOrNull() ?: return null
        val operations = ArrayList<ContentProviderOperation>()
        plan.name?.let { operations += name(id, mine, it) }
        fun list(list: ListPlan, type: String, kind: (String) -> Pair<Int, String?>) {
            list.deletes.mapTo(operations) { ContentProviderOperation.newDelete(dataRow(it)).withExpectedCount(1).build() }
            for (change in list.changes) {
                val row = ContentProviderOperation.newUpdate(dataRow(change.id)).withExpectedCount(1)
                change.text?.let { row.withValue(Data.DATA1, it) }
                change.label?.let { label -> kind(label).let { (number, words) -> row.withValue(Data.DATA2, number).withValue(Data.DATA3, words) } }
                operations += row.build()
            }
            for (add in list.adds) {
                val (number, words) = kind(add.label)
                operations += ContentProviderOperation.newInsert(Data.CONTENT_URI).withValue(Data.RAW_CONTACT_ID, into.id).withValue(Data.MIMETYPE, type)
                    .withValue(Data.DATA1, add.text).withValue(Data.DATA2, number).withValue(Data.DATA3, words).build()
            }
        }
        list(plan.numbers, Phone.CONTENT_ITEM_TYPE, ContactKinds::phone)
        list(plan.emails, Email.CONTENT_ITEM_TYPE, ContactKinds::email)
        resolver.applyBatch(ContactsContract.AUTHORITY, operations)
        return places.firstOrNull()?.let { lookupKey(it.id) }
    }

    private fun dataRow(id: Long) = ContentUris.withAppendedId(Data.CONTENT_URI, id)

    /** Where the shown name comes from; if that cannot be changed, another entry of the contact gets it and is preferred. Android splits it into its parts. */
    private fun name(contact: Long, mine: List<Place>, name: String): ContentProviderOperation {
        val source = query(ContentUris.withAppendedId(Contacts.CONTENT_URI, contact), arrayOf(Contacts.NAME_RAW_CONTACT_ID), null, emptyArray(), null) { if (it.moveToNext()) it.getLong(0) else 0L }
        val place = mine.firstOrNull { it.id == source } ?: mine.first()
        val row = query(
            Data.CONTENT_URI, arrayOf(Data._ID), "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(place.id.toString(), StructuredName.CONTENT_ITEM_TYPE), Data._ID,
        ) { if (it.moveToNext()) it.getLong(0) else null }
        val operation = if (row != null) ContentProviderOperation.newUpdate(dataRow(row)).withExpectedCount(1)
        else ContentProviderOperation.newInsert(Data.CONTENT_URI).withValue(Data.RAW_CONTACT_ID, place.id).withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
        operation.withValue(StructuredName.DISPLAY_NAME, name)
        if (place.id != source) operation.withValue(Data.IS_SUPER_PRIMARY, 1)
        return operation.build()
    }

    override fun star(lookupKey: String, starred: Boolean): String? {
        val id = contactId(lookupKey) ?: return null
        val contact = ContentUris.withAppendedId(Contacts.CONTENT_URI, id)
        resolver.update(contact, ContentValues().apply { put(Contacts.STARRED, if (starred) 1 else 0) }, null, null)
        val (now, key) = query(contact, arrayOf(Contacts.STARRED, Contacts.LOOKUP_KEY), null, emptyArray(), null) { if (it.moveToNext()) (it.getInt(0) != 0) to it.getString(1) else null } ?: return null
        if (now != starred) throw IllegalStateException("not saved")
        return key
    }

    private fun <T> query(uri: Uri, columns: Array<String>, where: String?, values: Array<String>, order: String?, read: (Cursor) -> T): T {
        checkPermission()
        val cursor = resolver.query(uri, columns, where, values, order) ?: throw IllegalStateException("no contacts")
        return cursor.use(read)
    }
}
