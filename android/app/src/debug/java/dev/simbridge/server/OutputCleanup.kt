package dev.simbridge.server

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Deletes old probe results (they contain call recordings). Strict on purpose: only
 * `<base>/<yyyyMMdd-HHmmss>/` with nothing in it but report.json and WAV files, never through a
 * symbolic link.
 */
internal object OutputCleanup {
    private val STAMP = Regex("\\d{8}-\\d{6}")
    private val OURS = Regex("report\\.json|[a-z0-9_-]+\\.wav")

    /** The result directories that [delete] would remove. */
    fun plan(base: File): List<File> {
        if (!isRealDir(base)) return emptyList()
        return base.listFiles().orEmpty().filter { dir ->
            STAMP.matches(dir.name) && isRealDir(dir) &&
                dir.listFiles().orEmpty().all { OURS.matches(it.name) && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
        }.sortedBy { it.name }
    }

    /** Returns how many directories are gone. */
    fun delete(base: File): Int = plan(base).count { dir ->
        dir.listFiles().orEmpty().forEach { it.delete() }
        dir.delete() // not recursive: anything that appeared meanwhile stays
    }

    private fun isRealDir(f: File) = Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)
}
