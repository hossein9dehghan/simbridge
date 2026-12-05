package dev.simbridge.link.contacts

/** A contact the iPhone wants to have saved, checked. Not a data class: `toString` must not print it. */
internal class NewContact(val name: String, val numbers: List<NewNumber>)

/** [kind] is one of Android's own, or null with the user's own words in [label]. */
internal class NewNumber(val number: String, val kind: Kind?, val label: String = "") {
    enum class Kind { MOBILE, HOME, WORK, MAIN, OTHER }
}

/**
 * The phone's contacts as something to write to. Methods throw [SecurityException] without WRITE_CONTACTS or
 * READ_CONTACTS, and another exception when Android refuses. What one method writes is written whole or not at all.
 */
internal interface ContactBook {
    fun checkPermission()

    /** Entries made after this call have larger ids. */
    fun newestEntry(): Long

    /** An entry newer than [after] with exactly this name and these numbers. */
    fun find(after: Long, contact: NewContact): Long?

    /** Makes an entry where the phone keeps new contacts; returns its id. */
    fun create(contact: NewContact): Long

    /** The key of the contact an entry belongs to now, or null if the entry is gone. */
    fun lookupKey(entry: Long): String?

    /** The numbers of a contact as they are shown, or null if there is no such contact. */
    fun numbers(lookupKey: String): List<SavedNumber>?

    /** Adds to what is there; returns the contact's key afterwards, or null if it is gone. */
    fun add(lookupKey: String, numbers: List<NewNumber>): String?

    /** Whether [checkPermission] would be content. */
    fun mayWrite(): Boolean

    /** What can be edited of a contact, or null if there is none. */
    fun card(lookupKey: String): ContactCard?

    /** Writes the differences; returns the contact's key afterwards, or null if it is gone. */
    fun edit(lookupKey: String, plan: EditPlan): String?

    /** One of Android's favourites, or not; returns the contact's key, or null if it is gone. */
    fun star(lookupKey: String, starred: Boolean): String?

    /** International form of a number dialled in this phone's country, or null. */
    fun e164(number: String): String?
}
