package dev.simbridge.remote.sync

import dev.simbridge.protocol.link.TransportKind
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.Normalizer

/** The limits and names of files.md. Pure. */
object FileRules {
    const val LARGEST = 1L shl 30
    const val LARGEST_OVER_BLUETOOTH = 1L shl 20

    /** Room that is left free beside what comes. */
    const val SPARE = 200L shl 20
    const val MOST_WAITING = 20
    const val LONGEST_NAME = 120
    const val IDLE_MS = 24 * 3600_000L
    const val PIECE_IN_CALL = 16 shl 10

    fun pieceLimit(kind: TransportKind?) = if (kind == TransportKind.TCP) 64 shl 10 else 4 shl 10

    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    fun isValid(id: String) = ID.matches(id)

    /** Only the last part of a path, without what could mislead or is not allowed in a file's name on either phone. */
    fun safeName(name: String): String {
        val last = Normalizer.normalize(name, Normalizer.Form.NFC).split('/', '\\').lastOrNull().orEmpty()
        val clean = StringBuilder()
        var i = 0
        while (i < last.length) {
            val c = last.codePointAt(i)
            i += Character.charCount(c)
            when (Character.getType(c).toByte()) {
                Character.CONTROL, Character.SURROGATE, Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> clean.append('_')
                // Marks that turn the direction of text around hide what a file is. The joiners of Persian stay.
                Character.FORMAT -> if (c == 0x200C || c == 0x200D) clean.appendCodePoint(c)
                else -> if (c < 128 && c.toChar() in ":*?\"<>|") clean.append('_') else clean.appendCodePoint(c)
            }
        }
        val trimmed = clean.toString().trim().trimStart('.')
        if (trimmed.isEmpty()) return "file"
        if (trimmed.codePointCount(0, trimmed.length) <= LONGEST_NAME) return trimmed
        val dot = trimmed.lastIndexOf('.')
        val ending = if (dot > 0) trimmed.substring(dot + 1) else ""
        if (ending.isEmpty() || ending.length >= 20) return cut(trimmed, LONGEST_NAME)
        return cut(trimmed.substring(0, dot), LONGEST_NAME - ending.length - 1) + "." + ending
    }

    private fun cut(text: String, points: Int) = text.substring(0, text.offsetByCodePoints(0, minOf(points, text.codePointCount(0, text.length))))
}

/**
 * Where files on their way are kept, in this app's own storage (no backup): what was received of one that comes, and the copy of one that goes. Blocking; any thread.
 * Nothing here logs a name or a size.
 */
open class FileDisk(private val directory: File?) {
    sealed interface Taken {
        data class Ok(val size: Long, val sha256: ByteArray) : Taken
        data object TooLarge : Taken
        data object Empty : Taken
        data object Unreadable : Taken
        data object NoSpace : Taken
    }

    private fun part(id: String) = directory?.let { File(it, "$id.part") }
    private fun copy(id: String) = directory?.let { File(it, "$id.out") }

    /** The copy of what goes, hashed while it is written. */
    fun take(source: () -> InputStream?, id: String): Taken {
        val target = copy(id) ?: return Taken.Unreadable
        return try {
            directory!!.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            val input = source() ?: return Taken.Unreadable
            input.use { stream ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(64 shl 10)
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > FileRules.LARGEST) {
                            out.close()
                            target.delete()
                            return Taken.TooLarge
                        }
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }
            }
            if (size == 0L) {
                target.delete()
                Taken.Empty
            } else Taken.Ok(size, digest.digest())
        } catch (_: IOException) {
            target.delete()
            if (hasRoom(0)) Taken.Unreadable else Taken.NoSpace
        } catch (_: SecurityException) {
            target.delete()
            Taken.Unreadable
        }
    }

    /** Of the copy that goes; null: it is gone. */
    fun read(id: String, offset: Long, length: Int): ByteArray? = try {
        copy(id)?.takeIf { it.isFile }?.let { file ->
            RandomAccessFile(file, "r").use { f ->
                f.seek(offset)
                val data = ByteArray(length)
                f.readFully(data)
                data
            }
        }
    } catch (_: IOException) {
        null
    }

    /** What has come of one. */
    fun received(id: String): Long = part(id)?.takeIf { it.isFile }?.length() ?: 0

    @Throws(IOException::class)
    fun append(id: String, data: ByteArray, at: Long) {
        val file = part(id) ?: throw IOException("nowhere")
        directory!!.mkdirs()
        RandomAccessFile(file, "rw").use { f ->
            f.setLength(at)
            f.seek(at)
            f.write(data)
        }
    }

    /** Room for [size] and what stays free beside it. */
    open fun hasRoom(size: Long): Boolean {
        val folder = directory ?: return false
        var at: File? = folder
        while (at != null && !at.exists()) at = at.parentFile
        return (at?.usableSpace ?: 0) >= FileRules.SPARE + 2 * size
    }

    /** The file that came, if it is whole; null: it is not what was offered. */
    fun whole(id: String, size: Long, sha256: ByteArray): File? {
        val file = part(id)?.takeIf { it.isFile && it.length() == size } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        return try {
            file.inputStream().use { input ->
                val buffer = ByteArray(64 shl 10)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            if (MessageDigest.isEqual(digest.digest(), sha256)) file else null
        } catch (_: IOException) {
            null
        }
    }

    fun drop(id: String) {
        part(id)?.delete()
        copy(id)?.delete()
    }

    /** Everything but what is still under way. */
    fun sweep(keeping: Set<String>) {
        directory?.listFiles()?.forEach { if (it.name.substringBeforeLast('.') !in keeping) it.delete() }
    }

    fun eraseAll() {
        directory?.deleteRecursively()
    }

    fun size(): Long = directory?.listFiles().orEmpty().sumOf { it.length() }
}
