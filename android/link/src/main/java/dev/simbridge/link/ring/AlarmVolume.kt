package dev.simbridge.link.ring

import dev.simbridge.link.store.AtomicTextFile
import java.io.IOException

/** The volume of the alarm stream. */
internal interface AlarmStream {
    val max: Int
    var volume: Int
}

/**
 * Raises the volume and puts it back, also in the next process when this one died in between: then only if it is still
 * what we set, because somebody may have changed it since.
 */
internal class AlarmVolume(private val stream: AlarmStream, private val file: AtomicTextFile) {
    private var original: Int? = null

    /** False: it stays lower. */
    fun raise(): Boolean {
        val max = stream.max
        val before = stream.volume
        if (before >= max) {
            original = before
            return true
        }
        try {
            file.write(listOf("$before $max"))
        } catch (_: IOException) {
            return false // nothing is changed that nobody could put back
        }
        original = before
        stream.volume = max
        return stream.volume >= max
    }

    /** Somebody pressed a volume key. */
    fun lowered(): Boolean = original != null && stream.volume < stream.max

    fun restore() {
        original?.let { stream.volume = it }
        original = null
        file.delete()
    }

    /** At the start of a process. */
    fun recover() {
        val (before, set) = file.read()?.firstOrNull()?.split(' ')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 }
            ?: return file.delete()
        if (stream.volume == set) stream.volume = before
        file.delete()
    }
}
