package dev.simbridge.link.contacts

/** One contact in a scan: enough to see that it changed. Not a data class: `toString` must not print the key, which can hold a name. */
internal class ContactStamp(val id: Long, val lookupKey: String, val updatedAtMs: Long)

/** A contact as it is sent. [numbers] in the order of the phone. [editable]: some of it. Not a data class: `toString` must not print it. */
internal class ContactDetails(
    val id: Long, val name: String, val numbers: List<SavedNumber>, val hasPhoto: Boolean,
    val starred: Boolean = false, val emails: List<SavedEmail> = emptyList(), val editable: Boolean = false,
)

/** [e164] as Android's contacts have it, empty if unknown. [word]: one of the protocol's kinds, or empty; [kind] as in [CardEntry]. */
internal class SavedNumber(val number: String, val e164: String, val label: String, val id: Long = 0, val word: String = "", val kind: String = "")

internal class SavedEmail(val address: String, val label: String, val id: Long, val word: String, val kind: String)

/**
 * The phone's contacts. Methods throw [SecurityException] without READ_CONTACTS, and another exception when the contacts
 * cannot be read right now (which is not the same as having none).
 */
internal interface ContactSource {
    fun checkPermission()

    /** Every contact with a phone number, one after the other, by ascending id. */
    fun scan(each: (ContactStamp) -> Unit)

    /** In any order; ids that are gone are left out. */
    fun details(ids: List<Long>): List<ContactDetails>

    /** The small photo, at most [Thumbnails.MAX_SIDE] pixels and [Thumbnails.MAX_BYTES] where that is possible. */
    fun thumbnail(id: Long): ByteArray?

    /** International form of a number dialled in this phone's country, or null. */
    fun e164(number: String): String?
}
