package dev.simbridge.remote.backup

import dev.simbridge.remote.memoryDb
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallStore
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.PhoneCall
import dev.simbridge.remote.store.PhoneSms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class BackupTest {
    private val fast = 100_000

    private fun filled(): Pair<MessageStore, CallStore> {
        val db = memoryDb()
        val messages = MessageStore(db)
        val calls = CallStore(db)
        messages.addHistory(
            listOf(
                PhoneSms(1, 10, "+989121234567", "Hello \"there\"\nsecond line", 1_000_000, false, MessageStatus.DELIVERED, 2),
                PhoneSms(2, 10, "+989121234567", "سلام", 2_000_000, true, MessageStatus.SENT, 2),
                PhoneSms(3, 11, "Bank", "Code 1234", 3_000_000, false, MessageStatus.DELIVERED, 1),
            ),
        )
        messages.setPinned(messages.find("Bank")!!, true)
        calls.add(listOf(PhoneCall(7, "+989121234567", 4_000_000, 61, CallKind.INCOMING, 2), PhoneCall(8, "", 5_000_000, 0, CallKind.MISSED, 1)), null)
        return messages to calls
    }

    private fun made(passphrase: String = "correct horse"): ByteArray {
        val (messages, calls) = filled()
        val out = ByteArrayOutputStream()
        val counts = Backup(messages, calls, "phone-a", fast).make(out, passphrase, 1_700_000_000_000)
        assertEquals(Backup.Counts(2, 3, 2), counts)
        return out.toByteArray()
    }

    @Test
    fun aBackupIsReadWholeAndRestoredOnceIntoAnotherStore() {
        val file = made()
        assertEquals("SBBK", String(file, 0, 4))
        val db = memoryDb()
        val messages = MessageStore(db)
        val calls = CallStore(db)
        val backup = Backup(messages, calls, "phone-a", fast)
        val found = backup.check({ file.inputStream() }, "correct horse")
        assertEquals(Backup.Counts(2, 3, 2), found.counts)
        assertEquals(1_700_000_000_000, found.createdMs)
        assertTrue(found.samePhone)
        val added = backup.restore({ file.inputStream() }, "correct horse", found.samePhone)
        assertEquals(3, added.messages)
        assertEquals(2, added.calls)
        val all = messages.conversations().flatMap { messages.latest(it.id, 10).messages }
        assertEquals(setOf("Hello \"there\"\nsecond line", "سلام", "Code 1234"), all.map { it.text }.toSet())
        assertTrue(all.none { it.unread })
        assertTrue(messages.conversations().first { it.address == "Bank" }.pinned)
        assertEquals(2, calls.list().size)
        // Twice changes nothing.
        assertEquals(0, backup.restore({ file.inputStream() }, "correct horse", true).messages)
        assertEquals(3, messages.conversations().sumOf { messages.latest(it.id, 10).messages.size })
        assertFalse(Backup(messages, calls, "phone-b", fast).check({ file.inputStream() }, "correct horse").samePhone)
    }

    private fun problem(file: ByteArray, passphrase: String = "correct horse"): BackupFile.Problem.Kind {
        val (messages, calls) = filled()
        try {
            Backup(messages, calls, "phone-a", fast).check({ file.inputStream() }, passphrase)
        } catch (e: BackupFile.Problem) {
            return e.kind
        }
        fail("read")
        error("")
    }

    @Test
    fun aWrongPassphraseAChangedFileAndACutOneAreNoticed() {
        val file = made()
        assertEquals(BackupFile.Problem.Kind.CANNOT_OPEN, problem(file, "wrong horse"))
        assertEquals(BackupFile.Problem.Kind.CANNOT_OPEN, problem(file.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }))
        assertEquals(BackupFile.Problem.Kind.NOT_OURS, problem("PK".toByteArray() + ByteArray(40)))
        assertEquals(BackupFile.Problem.Kind.TOO_NEW, problem(file.copyOf().also { it[4] = 2 }))
        // The header is authenticated too.
        assertEquals(BackupFile.Problem.Kind.CANNOT_OPEN, problem(file.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }))
        assertEquals(BackupFile.Problem.Kind.DAMAGED, problem(file.copyOf(file.size - 3)))
    }

    @Test
    fun theFormatIsTheOneOfTheIphone() {
        // RFC 7914's PBKDF2-HMAC-SHA256 vector.
        val key = BackupFile.key("passwd", "salt".toByteArray(), 1)
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc", key.joinToString("") { "%02x".format(it) })
        // A large backup spreads over pieces; the last one is marked.
        val out = ByteArrayOutputStream()
        val writer = BackupFile.Writer(out, "correct horse", fast)
        val line = "x".repeat(1000)
        repeat(600) { writer.line(line) }
        writer.finish()
        var lines = 0
        BackupFile.read(out.toByteArray().inputStream(), "correct horse") {
            assertEquals(line, it)
            lines++
        }
        assertEquals(600, lines)
        val header = out.toByteArray().copyOf(BackupFile.HEADER)
        assertEquals(fast, java.nio.ByteBuffer.wrap(header, 6, 4).int)
    }

    @Test
    fun jsonIsReadAsItIsWritten() {
        val text = Json.write(mapOf("b" to listOf(1L, 2.5, "x\u0001y"), "a" to true, "n" to null))
        assertEquals("{\"a\":true,\"b\":[1,2.5,\"x\\u0001y\"]}", text)
        assertEquals(mapOf("a" to true, "b" to listOf(1L, 2.5, "x\u0001y")), Json.read(text))
        assertEquals(mapOf("k" to "é/\n"), Json.read("{ \"k\" : \"\\u00e9\\/\\n\" }"))
        for (bad in listOf("{", "{\"a\":}", "[1,]", "\"x", "{} x")) try {
            Json.read(bad)
            fail(bad)
        } catch (_: Json.Malformed) {
        }
    }
}
