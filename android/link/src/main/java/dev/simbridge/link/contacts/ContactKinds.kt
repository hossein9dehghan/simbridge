package dev.simbridge.link.contacts

import android.content.ContentResolver
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone

/** Android's numbers for the kinds of numbers and e-mails, and the protocol's words for the common ones. */
internal object ContactKinds {
    private val PHONES = mapOf(
        "mobile" to Phone.TYPE_MOBILE, "home" to Phone.TYPE_HOME, "work" to Phone.TYPE_WORK, "main" to Phone.TYPE_MAIN, "other" to Phone.TYPE_OTHER,
    )
    private val EMAILS = mapOf("home" to Email.TYPE_HOME, "work" to Email.TYPE_WORK, "mobile" to Email.TYPE_MOBILE, "other" to Email.TYPE_OTHER)

    fun phoneWord(type: Int): String = PHONES.entries.firstOrNull { it.value == type }?.key.orEmpty()

    fun emailWord(type: Int): String = EMAILS.entries.firstOrNull { it.value == type }?.key.orEmpty()

    /** For [CardEntry.kind]. */
    fun kind(type: Int, words: String?): String = if (type == ContactsContract.CommonDataKinds.BaseTypes.TYPE_CUSTOM) "0 ${words.orEmpty()}" else "$type"

    /** The type, and the words of a custom one. */
    fun phone(label: String): Pair<Int, String?> = of(PHONES, label, Phone.TYPE_MOBILE)

    fun email(label: String): Pair<Int, String?> = of(EMAILS, label, Email.TYPE_OTHER)

    private fun of(types: Map<String, Int>, label: String, otherwise: Int): Pair<Int, String?> = when {
        label.isEmpty() -> otherwise to null
        else -> types[label.lowercase()]?.let { it to null } ?: (ContactsContract.CommonDataKinds.BaseTypes.TYPE_CUSTOM to label)
    }
}

/** Which accounts let their contacts be edited. */
internal class AndroidAccounts private constructor(private val readOnly: Set<String>) {
    /** [type] null: on the phone itself. */
    fun mayEdit(type: String?, isReadOnly: Boolean): Boolean = !isReadOnly && (type == null || (type !in readOnly && !SIM.containsMatchIn(type)))

    companion object {
        private val SIM = Regex("(^|[._])u?sim[0-9]*([._]|$)", RegexOption.IGNORE_CASE)

        /** A contact app's own entries come from an account that takes nothing back. A SIM card holds a name and a number and nothing else. */
        fun read(): AndroidAccounts = AndroidAccounts(
            ContentResolver.getSyncAdapterTypes().filter { it.authority == ContactsContract.AUTHORITY && !it.supportsUploading() }.mapTo(HashSet()) { it.accountType },
        )
    }
}
