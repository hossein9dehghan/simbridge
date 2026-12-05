package dev.simbridge.link.mms

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.files.Blob
import dev.simbridge.link.files.PullSource
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.MmsMessage
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The messaging app's store, `content://mms`, read only. */
internal class AndroidMmsStore(private val context: Context, private val sims: SimSource) : MmsStore {
    override fun maxId(): Long = query(Telephony.Mms.CONTENT_URI, arrayOf(ID), RECEIVED, emptyArray(), "$ID DESC") { c -> if (c.moveToNext()) c.getLong(0) else 0L } ?: 0L

    override fun after(id: Long, limit: Int) = messages("$RECEIVED AND $ID > ?", arrayOf(id.toString()), "$ID ASC", limit)

    override fun rows(sinceMs: Long, beforeMs: Long, limit: Int): List<MmsMessage> {
        val args = arrayListOf((sinceMs / 1_000).toString())
        var where = "$SHOWN AND $DATE >= ?"
        if (beforeMs != 0L) {
            where += " AND $DATE < ?"
            args += ((beforeMs + 999) / 1_000).toString()
        }
        return messages(where, args.toTypedArray(), "$DATE DESC, $ID DESC", limit)
    }

    override fun rowsAt(dateMs: Long, limit: Int) = messages("$SHOWN AND $DATE = ?", arrayOf((dateMs / 1_000).toString()), "$ID DESC", limit)

    /** Calls [onChange] (on the main thread) whenever messages change; returns a function that stops it. */
    fun observe(onChange: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        context.contentResolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, observer)
        context.contentResolver.registerContentObserver(Telephony.MmsSms.CONTENT_URI, true, observer) // some providers say it only there
        return { context.contentResolver.unregisterContentObserver(observer) }
    }

    private class Row(val id: Long, val thread: Long, val date: Long, val box: Int, val read: Boolean, val subscription: Int, val subject: String, val type: Int)

    private fun messages(where: String, args: Array<String>, order: String, limit: Int): List<MmsMessage> {
        val rows = query(Telephony.Mms.CONTENT_URI, COLUMNS, where, args, order) { c ->
            val out = ArrayList<Row>()
            while (out.size < limit && c.moveToNext()) {
                out += Row(
                    c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4) != 0, c.getInt(5),
                    MmsRows.subject(c.getString(6).orEmpty(), c.getInt(7)), c.getInt(8),
                )
            }
            out
        }.orEmpty()
        if (rows.isEmpty()) return emptyList()
        val own = sims.current().simsList.map { it.number }
        return rows.map { r ->
            val downloaded = r.type != MmsRows.NOTIFICATION
            MmsRows.message(r.id, r.thread, r.date, r.box, r.read, r.subscription, r.subject, downloaded, addresses(r.id), if (downloaded) parts(r.id) else emptyList(), own)
        }
    }

    private fun addresses(id: Long): List<MmsRows.Address> =
        query(Telephony.Mms.CONTENT_URI.buildUpon().appendPath(id.toString()).appendPath("addr").build(), arrayOf("address", "type"), null, emptyArray(), null) { c ->
            val out = ArrayList<MmsRows.Address>()
            while (c.moveToNext()) out += MmsRows.Address(c.getString(0).orEmpty(), c.getInt(1))
            out
        }.orEmpty()

    private fun parts(id: Long): List<MmsRows.Part> =
        query(PARTS, arrayOf("_id", "ct", "name", "fn", "cl", "text", "_data"), "mid = ?", arrayOf(id.toString()), "seq ASC, _id ASC") { c ->
            val out = ArrayList<MmsRows.Part>()
            while (out.size < 100 && c.moveToNext()) {
                val part = c.getLong(0)
                val type = c.getString(1).orEmpty().substringBefore(';').trim().lowercase()
                val name = (2..4).firstNotNullOfOrNull { c.getString(it)?.takeIf(String::isNotBlank) }.orEmpty()
                val text = if (type != "text/plain") null else c.getString(5) ?: if (c.isNull(6)) "" else readText(part)
                out += MmsRows.Part(part, type, name, text, text?.toByteArray()?.size?.toLong() ?: if (type == "application/smil") 0 else size(part))
            }
            out
        }.orEmpty()

    private fun readText(part: Long): String = try {
        context.contentResolver.openInputStream(uri(part))?.use { it.readNBytesCompat(MmsRows.MAX_TEXT * 4) }?.toString(Charsets.UTF_8).orEmpty()
    } catch (_: IOException) {
        ""
    }

    private fun java.io.InputStream.readNBytesCompat(most: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < most) {
            val n = read(buffer, 0, minOf(buffer.size, most - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun size(part: Long): Long = try {
        context.contentResolver.openAssetFileDescriptor(uri(part), "r")?.use { maxOf(0, it.length) } ?: 0
    } catch (_: IOException) {
        0
    } catch (_: RuntimeException) {
        0
    }

    private fun <T> query(uri: Uri, columns: Array<String>, where: String?, args: Array<String>, order: String?, read: (Cursor) -> T): T? =
        context.contentResolver.query(uri, columns, where, args, order)?.use(read)

    /** Pictures and other parts for FilePull. */
    inner class Parts : PullSource {
        override val gattLimit = 300L * 1024

        override fun open(peer: String, pull: FilePull): Blob? {
            val uri = uri(pull.mmsPartId)
            // Of a message that is still there; drafts are nobody's business.
            val type = query(PARTS, arrayOf("ct", "mid"), "_id = ?", arrayOf(pull.mmsPartId.toString()), null) { c -> if (c.moveToNext()) c.getString(0).orEmpty() to c.getLong(1) else null } ?: return null
            query(Telephony.Mms.CONTENT_URI, arrayOf(ID), "$SHOWN AND $ID = ?", arrayOf(type.second.toString()), null) { c -> c.moveToNext() }?.takeIf { it } ?: return null
            if (pull.thumbnail) return thumbnail(uri)?.let { jpeg -> Blob(jpeg.size.toLong()) { jpeg } }
            val inline = if (type.first.startsWith("text/")) inlineText(pull.mmsPartId) else null
            if (inline != null) return Blob(inline.size.toLong()) { inline.copyOfRange(pull.offset.toInt(), minOf(inline.size, pull.offset.toInt() + pull.length)) }
            val total = size(pull.mmsPartId)
            if (total <= 0) return null
            return Blob(total) {
                val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("gone")
                stream.use {
                    var left = pull.offset
                    while (left > 0) {
                        val n = it.skip(left)
                        if (n <= 0) throw IOException("short")
                        left -= n
                    }
                    it.readNBytesCompat(minOf(pull.length.toLong(), total - pull.offset).toInt())
                }
            }
        }

        private fun inlineText(part: Long): ByteArray? =
            query(PARTS, arrayOf("text"), "_id = ?", arrayOf(part.toString()), null) { c -> if (c.moveToNext()) c.getString(0)?.toByteArray() else null }

        /** Made for this request and not kept. The system's decoder, with a small target, so that a hostile picture is never whole in memory. */
        private fun thumbnail(uri: Uri): ByteArray? = try {
            val bitmap = if (Build.VERSION.SDK_INT < 28) oldThumbnail(uri) ?: return null else ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                if (longest.toLong() > 20_000) throw IOException("too large")
                val scale = minOf(1f, THUMBNAIL.toFloat() / longest)
                decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            QUALITIES.firstNotNullOfOrNull { quality ->
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray().takeIf { it.size <= THUMBNAIL_BYTES }
            }.also { bitmap.recycle() }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /** Android 8: BitmapFactory, first only the size, then every n-th pixel, so that no large picture is ever whole in memory. */
    private fun oldThumbnail(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0 || longest.toLong() > 20_000) return null
        var sample = 1
        while (longest / (sample * 2) >= THUMBNAIL) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val scale = minOf(1f, THUMBNAIL.toFloat() / maxOf(decoded.width, decoded.height))
        if (scale >= 1f) return decoded
        return Bitmap.createScaledBitmap(decoded, maxOf(1, (decoded.width * scale).toInt()), maxOf(1, (decoded.height * scale).toInt()), true).also { if (it !== decoded) decoded.recycle() }
    }

    private fun uri(part: Long): Uri = ContentUris.withAppendedId(PARTS, part)

    private companion object {
        const val ID = Telephony.Mms._ID
        const val DATE = Telephony.Mms.DATE
        const val RECEIVED = "${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_INBOX} AND ${Telephony.Mms.MESSAGE_TYPE} = ${MmsRows.RETRIEVED}"
        const val SHOWN = "${Telephony.Mms.MESSAGE_BOX} != ${Telephony.Mms.MESSAGE_BOX_DRAFTS}"
        val PARTS: Uri = Uri.parse("content://mms/part")
        val COLUMNS = arrayOf(
            ID, Telephony.Mms.THREAD_ID, DATE, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.READ, Telephony.Mms.SUBSCRIPTION_ID, Telephony.Mms.SUBJECT, Telephony.Mms.SUBJECT_CHARSET,
            Telephony.Mms.MESSAGE_TYPE,
        )
        const val THUMBNAIL = 240
        const val THUMBNAIL_BYTES = 12 * 1024
        val QUALITIES = intArrayOf(80, 60, 40, 20)
    }
}

private fun <T> IntArray.firstNotNullOfOrNull(transform: (Int) -> T?): T? {
    for (element in this) transform(element)?.let { return it }
    return null
}
