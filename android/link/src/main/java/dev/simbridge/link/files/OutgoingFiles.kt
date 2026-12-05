package dev.simbridge.link.files

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.FileState.State
import com.google.protobuf.ByteString
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Files that the user shared here for an iPhone (`files.md`): our own copies, until the iPhone has them or a day is over. Use from one thread. */
internal class OutgoingFiles(
    private val directory: File,
    private val wallMs: () -> Long,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val newId: () -> String,
    private val onChanged: () -> Unit,
) {
    enum class Added { OK, TOO_LARGE, TOO_MANY, UNREADABLE }

    private class Item(val peer: String, val offer: FileOffer, val createdMs: Long, val copy: File) {
        var state = State.ASKING
        var failure = FileState.Failure.FAILURE_UNSPECIFIED
        var endedMs = 0L
        var sent = 0L
        val over get() = state in FileRules.FINAL
    }

    private val store = AtomicTextFile(File(directory, "outgoing"))
    private val items = LinkedHashMap<String, Item>()
    private val active = HashMap<String, ControlSession>()
    private val asked = HashSet<ControlSession>()

    init {
        try {
            restore(store.read().orEmpty())
        } catch (_: IOException) {
        }
        directory.listFiles { f -> f.name.endsWith(COPY) }?.forEach { f -> if (items.values.none { it.copy == f }) f.delete() }
    }

    fun list(): List<FileTransfer> = items.values.map { FileTransfer(it.peer, it.offer.transferId, false, it.offer.name, it.offer.size, it.state, it.sent, it.failure) }

    fun has(peer: String, id: String) = items[id]?.peer == peer

    fun offers(peer: String): List<FileOffer> = items.values.filter { it.peer == peer && !it.over }.map { it.offer }

    fun states(peer: String): List<FileState> = items.values.filter { it.peer == peer }.map(::message)

    private fun message(item: Item): FileState =
        FileState.newBuilder().setTransferId(item.offer.transferId).setState(item.state).setReceived(item.sent).setFailure(item.failure).build()

    /** Copies [input], which the caller closes, for the iPhone [peer]. */
    fun add(peer: String, name: String, type: String, input: InputStream): Added {
        val mine = items.values.filter { it.peer == peer && !it.over }
        if (mine.size >= FileRules.MAX_WAITING) return Added.TOO_MANY
        val room = FileRules.MAX_FILE - mine.sumOf { it.offer.size }
        val id = newId()
        directory.mkdirs()
        val copy = File(directory, id + COPY)
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            copy.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > room) {
                        copy.delete()
                        return Added.TOO_LARGE
                    }
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
            }
        } catch (_: IOException) {
            copy.delete()
            return Added.UNREADABLE
        }
        if (size == 0L) {
            copy.delete()
            return Added.UNREADABLE
        }
        val offer = FileOffer.newBuilder().setTransferId(id).setName(FileRules.safeName(name)).setContentType(FileRules.safeType(type)).setSize(size)
            .setSha256(ByteString.copyFrom(digest.digest())).build()
        val item = Item(peer, offer, wallMs(), copy)
        items[id] = item
        save()
        active[peer]?.takeIf { it in asked }?.send(Envelope.newBuilder().setFileOffer(offer))
        later(FileRules.IDLE_MS) { sweep() }
        onChanged()
        return Added.OK
    }

    /** From here on this session is told of new ones. */
    fun onAsked(session: ControlSession) {
        asked += session
    }

    /** Null: no such file. The bytes that were asked for, or fewer. */
    fun read(peer: String, id: String, offset: Long, length: Int): Blob? {
        val item = items[id]?.takeIf { it.peer == peer && !it.over } ?: return null
        return Blob(item.offer.size) {
            val bytes = RandomAccessFile(item.copy, "r").use { file ->
                file.seek(offset)
                val n = minOf(length.toLong(), item.offer.size - offset).toInt()
                ByteArray(n).also(file::readFully)
            }
            item.sent = maxOf(item.sent, offset + bytes.size)
            if (item.state == State.ASKING) {
                item.state = State.RUNNING
                save()
            }
            onChanged()
            bytes
        }
    }

    /** The iPhone ends it. */
    fun end(peer: String, id: String, state: State, failure: FileState.Failure) {
        val item = items[id]?.takeIf { it.peer == peer && !it.over } ?: return
        if (state == State.DONE) item.sent = item.offer.size
        item.failure = failure
        finish(item, state)
    }

    /** Taken back by the user of this phone. */
    fun cancel(peer: String, id: String) {
        val item = items[id]?.takeIf { it.peer == peer && !it.over } ?: return
        finish(item, State.CANCELLED)
        tell(item)
    }

    fun dismiss(peer: String, id: String) {
        if (items[id]?.let { it.peer == peer && it.over } == true) {
            items.remove(id)
            save()
            onChanged()
        }
    }

    private fun tell(item: Item) {
        active[item.peer]?.takeIf { it in asked }?.send(Envelope.newBuilder().setFileState(message(item)))
    }

    private fun finish(item: Item, state: State) {
        item.state = state
        item.endedMs = wallMs()
        item.copy.delete()
        save()
        onChanged()
        later(FileRules.REMEMBER_MS) { sweep() }
    }

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    fun onClosed(session: ControlSession) {
        asked -= session
        active.values.remove(session)
    }

    fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        active.remove(peer)
        items.values.filter { it.peer == peer }.forEach {
            it.copy.delete()
            items.remove(it.offer.transferId)
        }
        save()
        onChanged()
    }

    fun sweep() {
        val now = wallMs()
        for (item in items.values.toList()) {
            if (item.over) {
                if (now - item.endedMs >= FileRules.REMEMBER_MS) {
                    items.remove(item.offer.transferId)
                    save()
                    onChanged()
                }
            } else if (now - item.createdMs >= FileRules.IDLE_MS) {
                finish(item, State.EXPIRED)
                tell(item)
            }
        }
    }

    private fun save() = try {
        store.write(
            listOf(HEADER) + items.values.map {
                listOf(it.peer, it.offer.transferId, it.offer.size, base64Url(it.offer.sha256.toByteArray()), it.state.number, it.failure.number, it.createdMs, it.endedMs, base64Url(it.offer.name.toByteArray()), it.offer.contentType)
                    .joinToString("\t")
            },
        )
    } catch (_: IOException) {
        // After a restart the copies without an entry are deleted; nothing is sent that nobody wants.
    }

    private fun restore(lines: List<String>) {
        if (lines.firstOrNull() != HEADER) return
        for (line in lines.drop(1)) {
            val f = line.split('\t')
            if (f.size != 10 || !FileRules.validId(f[1])) continue
            val sha = fromBase64Url(f[3])?.takeIf { it.size == 32 } ?: continue
            val name = fromBase64Url(f[8])?.toString(Charsets.UTF_8) ?: continue
            val offer = FileOffer.newBuilder().setTransferId(f[1]).setName(name).setContentType(f[9]).setSize(f[2].toLongOrNull() ?: continue).setSha256(ByteString.copyFrom(sha)).build()
            val item = Item(f[0], offer, f[6].toLongOrNull() ?: continue, File(directory, f[1] + COPY))
            item.state = State.forNumber(f[4].toIntOrNull() ?: continue) ?: continue
            item.failure = FileState.Failure.forNumber(f[5].toIntOrNull() ?: 0) ?: FileState.Failure.FAILURE_UNSPECIFIED
            item.endedMs = f[7].toLongOrNull() ?: 0
            if (!item.over && item.copy.length() != offer.size) {
                item.state = State.FAILED
                item.failure = FileState.Failure.SOURCE_GONE
                item.endedMs = wallMs()
            }
            items[f[1]] = item
        }
        if (items.isNotEmpty()) later(0) { sweep() }
    }

    private companion object {
        const val HEADER = "simbridge-files-out-1"
        const val COPY = ".send"
    }
}

/** Something that FilePull asks for; [read] is blocking and may throw IOException. */
internal class Blob(val total: Long, val read: () -> ByteArray)
