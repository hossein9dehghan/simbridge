package dev.simbridge.ui.remote

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.simbridge.R
import dev.simbridge.link.files.OldDownloads
import dev.simbridge.remote.sync.FileShelf
import dev.simbridge.remote.sync.FileTransfers
import java.io.File
import java.io.IOException

/** Files of the second phone with Android: what the user shares or picks, and where what came is stored. Nothing here logs a name or a size. */
internal object RemoteFiles {
    /** Null: copied, and offered now or at the next connection. */
    suspend fun offer(context: Context, files: FileTransfers, uri: Uri): FileTransfers.AddProblem? {
        val resolver = context.applicationContext.contentResolver
        val name = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: RuntimeException) {
            null
        } ?: uri.lastPathSegment ?: "file"
        val type = try {
            resolver.getType(uri)
        } catch (_: RuntimeException) {
            null
        }.orEmpty()
        return files.add({ resolver.openInputStream(uri) }, name, type)
    }

    fun problem(problem: FileTransfers.AddProblem): Int = when (problem) {
        FileTransfers.AddProblem.TOO_LARGE -> R.string.files_too_large
        FileTransfers.AddProblem.EMPTY -> R.string.r_files_empty
        FileTransfers.AddProblem.UNREADABLE -> R.string.r_files_unreadable
        FileTransfers.AddProblem.NO_SPACE -> R.string.files_no_space
        FileTransfers.AddProblem.TOO_MANY -> R.string.files_too_many
        FileTransfers.AddProblem.NOT_KEPT -> R.string.files_failed
    }

    /** Downloads/SimBridge; Android gives a second file of the same name a number. The answer is the file's address, to open it later. */
    class Shelf(context: Context) : FileShelf {
        private val app = context.applicationContext
        private val resolver = app.contentResolver

        /** Android 8 and 9: SimBridge's own folder, opened through the app's FileProvider (`res/xml/old_downloads.xml`). */
        private fun old(file: File, name: String): String? = try {
            val saved = OldDownloads.save(app, file, name)
            androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".oldfiles", saved).toString()
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        override fun store(file: File, name: String, type: String): String? {
            if (Build.VERSION.SDK_INT < 29) return old(file, name) // OldDownloads
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                if (type.isNotEmpty()) put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SimBridge")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = try {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            } catch (_: RuntimeException) {
                null
            } ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: throw IOException("closed")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                uri.toString()
            } catch (_: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: RuntimeException) {
                }
                null
            }
        }
    }
}
