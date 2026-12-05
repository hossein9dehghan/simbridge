package dev.simbridge.link.ble

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import java.io.File
import java.io.IOException

/**
 * Under which addresses iPhones had a session lately, so that the next process knows a link of ours from a watch. Only
 * hashes are kept, and an iPhone changes its address about every 15 minutes. Not thread-safe.
 */
internal class RecentCentrals(file: File) {
    private val file = AtomicTextFile(file)
    private val tags: ArrayDeque<String> by lazy { ArrayDeque(load()) }

    operator fun contains(address: String) = tag(address) in tags

    fun remember(address: String) {
        val tag = tag(address)
        if (tag in tags) return
        tags += tag
        while (tags.size > CAPACITY) tags.removeFirst()
        try {
            file.write(listOf(HEADER) + tags)
        } catch (_: IOException) {
            // Costs the next process a second look only.
        }
    }

    private fun tag(address: String) = peerTag(address.toByteArray())

    private fun load(): List<String> {
        val lines = try {
            file.read().orEmpty()
        } catch (_: IOException) {
            return emptyList()
        }
        return if (lines.firstOrNull() == HEADER) lines.drop(1).takeLast(CAPACITY) else emptyList()
    }

    companion object {
        const val CAPACITY = 8
        private const val HEADER = "simbridge-centrals-1"
    }
}
