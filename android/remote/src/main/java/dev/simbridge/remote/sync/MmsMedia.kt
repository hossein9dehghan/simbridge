package dev.simbridge.remote.sync

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.store.TextSeal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Pictures and files of MMS on this phone: thumbnails, and what the user has opened. Encrypted like the texts. [directory] null: nothing is kept. */
class Pictures(private val directory: File?, private val seal: TextSeal, private val limit: Long = 200L shl 20) {
    fun thumbnail(key: String): ByteArray? = read("$key.thumb")
    fun original(key: String): ByteArray? = read("$key.orig")
    fun keepThumbnail(key: String, data: ByteArray) = write("$key.thumb", data)

    fun keepOriginal(key: String, data: ByteArray) {
        write("$key.orig", data)
        prune()
    }

    private fun read(name: String): ByteArray? = directory?.let { File(it, name) }?.takeIf { it.isFile }?.let {
        try {
            seal.open(it.readBytes())
        } catch (_: IOException) {
            null
        }
    }

    /** A picture that cannot be kept is fetched again. */
    private fun write(name: String, data: ByteArray) {
        val folder = directory ?: return
        try {
            folder.mkdirs()
            val part = File(folder, "$name.new")
            part.writeBytes(seal.seal(data))
            if (!part.renameTo(File(folder, name))) part.delete()
        } catch (_: IOException) {
        }
    }

    /** The oldest originals go first, never the one that was just fetched. */
    private fun prune() {
        val originals = directory?.listFiles { f -> f.name.endsWith(".orig") }.orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        originals.forEachIndexed { i, file ->
            total += file.length()
            if (i > 0 && total > limit) file.delete()
        }
    }

    fun remove(keys: List<String>) = keys.forEach { key -> listOf("$key.thumb", "$key.orig").forEach { directory?.let { d -> File(d, it).delete() } } }

    fun eraseAll() {
        directory?.deleteRecursively()
    }

    fun size(): Long = directory?.listFiles().orEmpty().sumOf { it.length() }
}

/** Thumbnails and originals of MMS, fetched when they are looked at (mms.md). Any thread. */
class MmsMedia(private val link: PhoneLink, private val pictures: Pictures, private val pauseMs: Long = 2_000) {
    sealed interface Fetch {
        /** 0 to 100; null: just begun. */
        data class Loading(val percent: Int?) : Fetch
        data object NeedsWifi : Fetch

        /** The phone has deleted it. */
        data object Gone : Fetch
        data object TooLarge : Fetch
        data object Failed : Fetch
    }

    private val fetches = MutableStateFlow(emptyMap<String, Fetch>())

    /** What is being fetched, or why it is not here. */
    val state: StateFlow<Map<String, Fetch>> get() = fetches

    /** One at a time. */
    private val gate = Mutex()

    /** Not asked for again on this connection. */
    private val missing = HashSet<String>()

    /** A new session: what failed may be tried again. */
    fun connected() {
        synchronized(missing) { missing.clear() }
        fetches.update { all -> all.filterValues { it !is Fetch.Failed && it !is Fetch.NeedsWifi } }
    }

    /** A JPEG; null: not now. */
    suspend fun thumbnail(content: MmsContent, part: MmsAttachment): ByteArray? {
        val key = content.key(part)
        pictures.thumbnail(key)?.let { return it }
        if (!part.thumbnail || synchronized(missing) { key in missing }) return null
        return gate.withLock {
            pictures.thumbnail(key)?.let { return it }
            for (i in 0 until TRIES) {
                try {
                    val data = pull(FilePull.newBuilder().setMmsPartId(part.id).setThumbnail(true)).data.toByteArray()
                    if (data.isEmpty() || data.size > LARGEST_THUMBNAIL) break
                    pictures.keepThumbnail(key, data)
                    return@withLock data
                } catch (e: LinkFailure) {
                    if (!e.isRemote(ProtoError.Code.BUSY)) break
                    delay(pauseMs)
                }
            }
            synchronized(missing) { missing += key }
            null
        }
    }

    /** The whole; null: [state] says why. */
    suspend fun original(content: MmsContent, part: MmsAttachment): ByteArray? {
        val key = content.key(part)
        pictures.original(key)?.let { return it }
        return fetch(part, key)?.also { pictures.keepOriginal(key, it) }
    }

    /** The text of a message that came cut; null: [state] says why. */
    suspend fun text(content: MmsContent): String? {
        val part = content.parts.firstOrNull { it.isText } ?: return null
        return fetch(part, content.key(part))?.toString(Charsets.UTF_8)
    }

    private suspend fun fetch(part: MmsAttachment, key: String): ByteArray? {
        if (fetches.value[key] is Fetch.Loading) return null
        if (part.size > LARGEST) return ended(key, Fetch.TooLarge)
        if (link.state.value.let { it.activeSession != null && !hasWifi() } && part.size > LARGEST_OVER_BLUETOOTH) return ended(key, Fetch.NeedsWifi)
        fetches.update { it + (key to Fetch.Loading(null)) }
        val result = ByteArrayOutputStream()
        var total = -1L
        var refusals = 0
        while (true) {
            try {
                val piece = if (hasWifi()) PIECE_WIFI else PIECE_BLUETOOTH
                val chunk = gate.withLock { pull(FilePull.newBuilder().setMmsPartId(part.id).setOffset(result.size().toLong()).setLength(piece)) }
                val whole = chunk.total
                if (whole > LARGEST) return ended(key, Fetch.TooLarge)
                if (whole <= 0 || (total >= 0 && total != whole) || chunk.data.isEmpty || chunk.data.size() > piece || result.size() + chunk.data.size() > whole || chunk.offset != result.size().toLong()) {
                    return ended(key, Fetch.Failed)
                }
                total = whole
                chunk.data.writeTo(result)
                if (result.size().toLong() == whole) {
                    fetches.update { it - key }
                    return result.toByteArray()
                }
                fetches.update { it + (key to Fetch.Loading((result.size() * 100L / whole).toInt())) }
            } catch (e: LinkFailure) {
                when {
                    e.isRemote(ProtoError.Code.BUSY) && !hasWifi() && part.size > LARGEST_OVER_BLUETOOTH -> return ended(key, Fetch.NeedsWifi)
                    e.isRemote(ProtoError.Code.BUSY) && refusals < REFUSALS -> {
                        refusals++
                        delay(pauseMs)
                    }
                    e.isRemote(ProtoError.Code.NOT_FOUND) -> return ended(key, Fetch.Gone)
                    else -> return ended(key, Fetch.Failed)
                }
            }
        }
    }

    private fun ended(key: String, why: Fetch): ByteArray? {
        fetches.update { it + (key to why) }
        return null
    }

    /** Wi-Fi if it is open, also while messages are on Bluetooth. */
    private fun hasWifi() = link.state.value.let { it.wifiSession != null || it.activeKind == TransportKind.TCP }

    private suspend fun pull(pull: FilePull.Builder): FileChunk {
        val envelope = Envelope.newBuilder().setFilePull(pull)
        val wifi = link.state.value.wifiSession
        val reply = if (wifi != null) link.requestOnOpen(wifi, envelope) else link.request(envelope)
        if (!reply.hasFileChunk()) throw LinkFailure(LinkFailure.Kind.REMOTE)
        return reply.fileChunk
    }

    fun forget(keys: List<String>) {
        pictures.remove(keys)
        fetches.update { it - keys.toSet() }
    }

    fun eraseAll() {
        pictures.eraseAll()
        fetches.value = emptyMap()
    }

    companion object {
        /** Over Bluetooth; larger ones are not given there. */
        const val LARGEST_OVER_BLUETOOTH = 300L shl 10
        const val LARGEST = 10L shl 20
        private const val LARGEST_THUMBNAIL = 64 shl 10
        private const val PIECE_WIFI = 64 shl 10
        private const val PIECE_BLUETOOTH = 4 shl 10
        private const val TRIES = 5
        private const val REFUSALS = 10
    }
}
