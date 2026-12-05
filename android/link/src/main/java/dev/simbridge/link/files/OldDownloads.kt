package dev.simbridge.link.files

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.IOException

/**
 * Android 8 and 9 (API 26 to 28): MediaStore's Downloads is from 10, and the shared Downloads folder needs a storage permission that
 * SimBridge does not ask for. There received files go into SimBridge's own folder on the phone's storage
 * (Android/data/dev.simbridge/files/Download/SimBridge), which file managers show and which Android deletes with the app; the screens say so.
 */
object OldDownloads {
    /** This phone keeps received files in SimBridge's own folder instead of Downloads. */
    val used: Boolean get() = Build.VERSION.SDK_INT < 29

    fun folder(context: Context): File = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "Download"), "SimBridge")

    /** Copies [file] there under [name], or a free name like it. The answer is the new file. */
    fun save(context: Context, file: File, name: String): File {
        val dir = folder(context)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("no folder")
        val target = File(dir, freeName(safeName(name)) { File(dir, it).exists() })
        try {
            file.inputStream().use { input -> target.outputStream().use { input.copyTo(it, 256 * 1024) } }
        } catch (e: IOException) {
            target.delete()
            throw e
        }
        return target
    }

    /** Only a name, never a path: what the other device calls a file must not leave the folder. No Android types. */
    fun safeName(name: String): String {
        val last = name.replace('\\', '/').substringAfterLast('/').filter { it >= ' ' && it != ':' && it != '*' && it != '?' && it != '"' && it != '<' && it != '>' && it != '|' }.trim()
        return when {
            last.isEmpty() || last == "." || last == ".." -> "file"
            last.length > 120 -> last.takeLast(120)
            else -> last
        }
    }

    /** "a.txt", then "a (1).txt", "a (2).txt", as MediaStore names a second file of the same name. No Android types. */
    fun freeName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val end = name.substring(dot)
        var n = 1
        while (taken("$base ($n)$end")) n++
        return "$base ($n)$end"
    }
}
