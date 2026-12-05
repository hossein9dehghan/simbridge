package dev.simbridge.remote.store

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import dev.simbridge.link.key.Seal
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url

/** One row of an answer. */
interface Row {
    fun long(i: Int): Long
    fun text(i: Int): String
    fun blob(i: Int): ByteArray
    fun int(i: Int): Int = long(i).toInt()
    fun flag(i: Int): Boolean = long(i) != 0L
}

/**
 * The little of SQLite that the store needs. One thread at a time. Android 10 has SQLite 3.22: no upsert, no window functions, no RETURNING.
 * Arguments are Long, Int, Boolean, String, ByteArray or null.
 */
interface Sql : AutoCloseable {
    fun exec(sql: String, vararg args: Any?)

    /** Returns the new row's id. */
    fun insert(sql: String, vararg args: Any?): Long
    fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T>

    /** All or nothing. Not nested. */
    fun <T> transaction(body: () -> T): T
}

/** Android's own SQLite. */
class AndroidSql(context: Context, file: File) : Sql {
    private val db: SQLiteDatabase = run {
        file.parentFile?.mkdirs()
        context.openOrCreateDatabase(file.path, Context.MODE_ENABLE_WRITE_AHEAD_LOGGING, null).also {
            it.execSQL("PRAGMA foreign_keys = OFF")
            // Deleted texts are overwritten, not only marked as free.
            it.rawQuery("PRAGMA secure_delete = ON", null).use { c -> c.moveToFirst() }
        }
    }

    private fun bind(program: SQLiteProgram, args: Array<out Any?>) = args.forEachIndexed { i, a ->
        when (a) {
            null -> program.bindNull(i + 1)
            is Long -> program.bindLong(i + 1, a)
            is Int -> program.bindLong(i + 1, a.toLong())
            is Boolean -> program.bindLong(i + 1, if (a) 1 else 0)
            is ByteArray -> program.bindBlob(i + 1, a)
            else -> program.bindString(i + 1, a.toString())
        }
    }

    override fun exec(sql: String, vararg args: Any?) = db.compileStatement(sql).use {
        bind(it, args)
        it.execute()
    }

    override fun insert(sql: String, vararg args: Any?): Long = db.compileStatement(sql).use {
        bind(it, args)
        it.executeInsert()
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T> =
        db.rawQueryWithFactory({ _, driver, table, query ->
            bind(query, args)
            SQLiteCursor(driver, table, query)
        }, sql, null, "").use { c ->
            val mine = object : Row {
                override fun long(i: Int) = c.getLong(i)
                override fun text(i: Int): String = c.getString(i).orEmpty()
                override fun blob(i: Int): ByteArray = if (c.getType(i) == Cursor.FIELD_TYPE_NULL) ByteArray(0) else c.getBlob(i) ?: ByteArray(0)
            }
            buildList { while (c.moveToNext()) add(row(mine)) }
        }

    override fun <T> transaction(body: () -> T): T {
        db.beginTransaction()
        try {
            return body().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = db.close()
}

/**
 * Encrypts what people wrote and who they are, in the database. Not for what is searched for or sorted by: dates, ids, states. [tag] makes a word of a text
 * that is the same for the same text, and tells nothing else.
 */
interface TextSeal {
    fun seal(plain: ByteArray): ByteArray

    /** Null: it was not made by this key. */
    fun open(sealed: ByteArray): ByteArray?
    fun tag(text: String): String
}

fun TextSeal.sealText(text: String): ByteArray = if (text.isEmpty()) ByteArray(0) else seal(text.toByteArray())
fun TextSeal.openText(sealed: ByteArray): String = if (sealed.isEmpty()) "" else open(sealed)?.toString(Charsets.UTF_8).orEmpty()

/** AES-256-GCM in this process: some microseconds a row, where Android Keystore would take milliseconds. Keystore encrypts the key ([StoreKey]). */
class AesSeal(key: ByteArray) : TextSeal {
    private val aes = SecretKeySpec(hmac(key, "SimBridge store text"), "AES")
    private val tags = hmac(key, "SimBridge store tag")
    private val random = SecureRandom()

    private fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(text.toByteArray())
    }

    override fun seal(plain: ByteArray): ByteArray {
        val iv = ByteArray(IV).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aes, GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray? = if (sealed.size <= IV) null else try {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, sealed, 0, IV))
            doFinal(sealed, IV, sealed.size - IV)
        }
    } catch (_: AEADBadTagException) {
        null
    }

    override fun tag(text: String): String = base64Url(hmac(tags, text).copyOf(12))

    private companion object {
        const val IV = 12
    }
}

/** The key of the texts, in [file] encrypted by [seal]. */
class StoreKey(private val file: AtomicTextFile, private val seal: Seal, private val random: SecureRandom = SecureRandom()) {
    /** Null: what was stored with it can never be read again. Throws if it cannot be read now. */
    fun load(): ByteArray? {
        val lines = file.read() ?: return null
        val sealed = lines.getOrNull(1)?.takeIf { lines[0] == HEADER }?.let(::fromBase64Url) ?: return null
        return seal.open(sealed)?.takeIf { it.size == 32 }
    }

    fun create(): ByteArray = ByteArray(32).also(random::nextBytes).also { file.write(listOf(HEADER, base64Url(seal.seal(it)))) }

    private companion object {
        const val HEADER = "simbridge-store-key-1"
    }
}

/** Small records of our own as bytes. */
internal fun pack(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()

/** Null: not what [pack] made. */
internal fun <T> unpack(bytes: ByteArray, body: DataInputStream.() -> T): T? = try {
    DataInputStream(ByteArrayInputStream(bytes)).body()
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    null
}

/** Longer than writeUTF allows. */
internal fun DataOutputStream.writeText(text: String) = writeBytes(text.toByteArray())

internal fun DataOutputStream.writeBytes(bytes: ByteArray) {
    writeInt(bytes.size)
    write(bytes)
}

internal fun DataInputStream.readBlock(): ByteArray {
    val n = readInt()
    if (n < 0 || n > available()) throw IOException("damaged")
    return ByteArray(n).also(::readFully)
}

internal fun DataInputStream.readText(): String = readBlock().toString(Charsets.UTF_8)

internal fun <T> DataInputStream.readMany(read: () -> T): List<T> = List(readInt().also { if (it !in 0..1_000_000) throw IOException("damaged") }) { read() }
