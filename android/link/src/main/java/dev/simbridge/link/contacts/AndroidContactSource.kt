package dev.simbridge.link.contacts

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.RawContacts
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** The system contacts. Photos are read from their thumbnail only. */
internal class AndroidContactSource(private val context: Context) : ContactSource {
    private val resolver = context.contentResolver
    private val telephony = context.getSystemService(TelephonyManager::class.java)

    override fun checkPermission() {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("READ_CONTACTS")
        }
    }

    /** The cursor loads its rows in windows: three small columns at a time, never all of them. */
    override fun scan(each: (ContactStamp) -> Unit) = query(
        Contacts.CONTENT_URI,
        arrayOf(Contacts._ID, Contacts.LOOKUP_KEY, Contacts.CONTACT_LAST_UPDATED_TIMESTAMP, Contacts.STARRED),
        "${Contacts.HAS_PHONE_NUMBER} = 1",
        "${Contacts._ID} ASC",
    ) { c ->
        while (c.moveToNext()) {
            val key = c.getString(1)
            // A new favourite does not always have a new time.
            if (!key.isNullOrEmpty()) each(ContactStamp(c.getLong(0), key, c.getLong(2) * 2 + c.getInt(3).coerceIn(0, 1)))
        }
    }

    override fun details(ids: List<Long>): List<ContactDetails> {
        val some = ids.joinToString(",", "(", ")") // numbers, not text
        val numbers = HashMap<Long, ArrayList<SavedNumber>>()
        query(
            Phone.CONTENT_URI,
            arrayOf(Phone.CONTACT_ID, Phone.NUMBER, Phone.NORMALIZED_NUMBER, Phone.TYPE, Phone.LABEL, Phone._ID),
            "${Phone.CONTACT_ID} IN $some",
            "${Phone.IS_SUPER_PRIMARY} DESC, ${Phone._ID} ASC",
        ) { c ->
            while (c.moveToNext()) {
                numbers.getOrPut(c.getLong(0)) { ArrayList() } += SavedNumber(
                    c.getString(1).orEmpty(), c.getString(2).orEmpty(), phoneLabel(c.getInt(3), c.getString(4)), c.getLong(5), ContactKinds.phoneWord(c.getInt(3)),
                    ContactKinds.kind(c.getInt(3), c.getString(4)),
                )
            }
        }
        val emails = HashMap<Long, ArrayList<SavedEmail>>()
        query(
            Email.CONTENT_URI, arrayOf(Email.CONTACT_ID, Email.ADDRESS, Email.TYPE, Email.LABEL, Email._ID), "${Email.CONTACT_ID} IN $some",
            "${Email.IS_SUPER_PRIMARY} DESC, ${Email._ID} ASC",
        ) { c ->
            while (c.moveToNext()) {
                emails.getOrPut(c.getLong(0)) { ArrayList() } += SavedEmail(
                    c.getString(1).orEmpty(), emailLabel(c.getInt(2), c.getString(3)), c.getLong(4), ContactKinds.emailWord(c.getInt(2)),
                    ContactKinds.kind(c.getInt(2), c.getString(3)),
                )
            }
        }
        val editable = HashSet<Long>()
        val accounts = AndroidAccounts.read()
        query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts.CONTACT_ID, RawContacts.ACCOUNT_TYPE, RawContacts.RAW_CONTACT_IS_READ_ONLY),
            "${RawContacts.CONTACT_ID} IN $some AND ${RawContacts.DELETED} = 0", null,
        ) { c -> while (c.moveToNext()) if (accounts.mayEdit(c.getString(1), c.getInt(2) != 0)) editable += c.getLong(0) }
        val out = ArrayList<ContactDetails>()
        query(Contacts.CONTENT_URI, arrayOf(Contacts._ID, Contacts.DISPLAY_NAME_PRIMARY, Contacts.PHOTO_THUMBNAIL_URI, Contacts.STARRED), "${Contacts._ID} IN $some", null) { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += ContactDetails(id, c.getString(1).orEmpty(), numbers[id].orEmpty(), !c.isNull(2), c.getInt(3) != 0, emails[id].orEmpty(), id in editable)
            }
        }
        return out
    }

    fun phoneLabel(type: Int, words: String?): String = Phone.getTypeLabel(context.resources, type, words.orEmpty()).toString()

    fun emailLabel(type: Int, words: String?): String = Email.getTypeLabel(context.resources, type, words.orEmpty()).toString()

    override fun thumbnail(id: Long): ByteArray? = try {
        val contact = ContentUris.withAppendedId(Contacts.CONTENT_URI, id)
        val data = Contacts.openContactPhotoInputStream(resolver, contact, false)?.use(::read)
        when {
            data == null -> null
            Thumbnails.fits(data) -> data
            else -> shrink(data)
        }
    } catch (_: IOException) {
        null // the contact is sent without one
    }

    private fun read(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() <= MAX_READ) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
        }
        return null
    }

    /** PNGs, and the larger thumbnails of some makers. */
    private fun shrink(data: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest !in 1..MAX_DECODED) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(maxOf(1, longest / Thumbnails.MAX_SIDE))
        }
        val picture = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: return null
        val scale = minOf(1f, Thumbnails.MAX_SIDE.toFloat() / maxOf(picture.width, picture.height))
        val small = Bitmap.createScaledBitmap(picture, maxOf(1, (picture.width * scale).toInt()), maxOf(1, (picture.height * scale).toInt()), true)
        for (quality in QUALITIES) {
            val jpeg = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
            if (Thumbnails.fits(jpeg)) return jpeg
        }
        return null
    }

    override fun e164(number: String): String? =
        country().let { if (it.isEmpty()) null else PhoneNumberUtils.formatNumberToE164(number, it) }

    /** Where the SIM is at home, as people save numbers; otherwise where the phone is. */
    private fun country(): String = telephony.simCountryIso.orEmpty().ifEmpty { telephony.networkCountryIso.orEmpty() }.uppercase()

    /** Calls [onChange] (on the main thread) whenever contacts change; returns a function that stops it. */
    fun observe(onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        resolver.registerContentObserver(Contacts.CONTENT_URI, true, observer)
        return { resolver.unregisterContentObserver(observer) }
    }

    private fun query(uri: Uri, columns: Array<String>, where: String, order: String?, read: (Cursor) -> Unit) {
        checkPermission()
        val cursor = resolver.query(uri, columns, where, null, order) ?: throw IllegalStateException("no contacts")
        cursor.use(read)
    }

    private companion object {
        const val MAX_READ = 256 * 1024
        const val MAX_DECODED = 2_048
        val QUALITIES = intArrayOf(85, 70, 50)
    }
}
