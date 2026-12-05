package dev.simbridge.remote

import dev.simbridge.remote.store.AesSeal
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.Row
import dev.simbridge.remote.store.Sql
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import kotlin.coroutines.EmptyCoroutineContext

/** A real SQLite on this computer. */
class JdbcSql(file: File? = null) : Sql {
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite:${file?.path ?: ":memory:"}")

    /** Every change fails. */
    var broken = false

    private fun <T> prepared(sql: String, args: Array<out Any?>, body: (PreparedStatement) -> T): T = db.prepareStatement(sql).use { s ->
        args.forEachIndexed { i, a ->
            when (a) {
                is Boolean -> s.setLong(i + 1, if (a) 1 else 0)
                is ByteArray -> s.setBytes(i + 1, a)
                else -> s.setObject(i + 1, a)
            }
        }
        body(s)
    }

    override fun exec(sql: String, vararg args: Any?) {
        if (broken) error("disk full")
        prepared(sql, args) { it.execute() }
    }

    override fun insert(sql: String, vararg args: Any?): Long {
        if (broken) error("disk full")
        prepared(sql, args) { it.executeUpdate() }
        return query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T> = prepared(sql, args) { s ->
        val r = s.executeQuery()
        val mine = object : Row {
            override fun long(i: Int) = r.getLong(i + 1)
            override fun text(i: Int): String = r.getString(i + 1).orEmpty()
            override fun blob(i: Int): ByteArray = r.getBytes(i + 1) ?: ByteArray(0)
        }
        buildList { while (r.next()) add(row(mine)) }
    }

    override fun <T> transaction(body: () -> T): T {
        db.autoCommit = false
        try {
            return body().also { db.commit() }
        } catch (e: Throwable) {
            db.rollback()
            throw e
        } finally {
            db.autoCommit = true
        }
    }

    override fun close() = db.close()
}

fun memoryDb(sql: Sql = JdbcSql()) = PhoneDb(sql, AesSeal(ByteArray(32) { it.toByte() }), EmptyCoroutineContext)
