package dev.simbridge.link.store

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A small text file that is replaced as a whole: after a crash it holds either the old or the new content. */
class AtomicTextFile(private val file: File) {
    /** The lines, or null if the file does not exist. */
    fun read(): List<String>? = if (file.exists()) file.readLines() else null

    fun write(lines: List<String>) {
        file.absoluteFile.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(lines.joinToString("") { "$it\n" }.toByteArray())
            out.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("cannot replace file")
    }

    fun delete() {
        if (file.exists() && !file.delete()) throw IOException("cannot delete file")
    }
}

fun base64Url(data: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data)

fun fromBase64Url(text: String): ByteArray? = try {
    java.util.Base64.getUrlDecoder().decode(text)
} catch (_: IllegalArgumentException) {
    null
}

/** A short stable name for a paired phone in local bookkeeping files. */
fun peerTag(staticKey: ByteArray): String =
    base64Url(java.security.MessageDigest.getInstance("SHA-256").digest(staticKey).copyOf(12))
