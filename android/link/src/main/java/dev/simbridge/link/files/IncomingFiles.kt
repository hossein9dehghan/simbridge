package dev.simbridge.link.files

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.FileState.Failure
import dev.simbridge.protocol.v1.FileState.State
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import dev.simbridge.protocol.v1.Error as ProtoError

/** Where received files end up. */
internal interface FileSink {
    fun freeBytes(): Long

    /** Blocking: a checked file, to where the user sees it. */
    @Throws(IOException::class)
    fun publish(file: File, name: String, contentType: String)
}

/**
 * Files that iPhones send (`files.md`). We ask for every piece, so nothing comes that we did not want. One file at a time for each
 * iPhone. What was received lies in [directory] until it is whole and checked. Use from one thread.
 */
internal class IncomingFiles(
    private val directory: File,
    private val sink: FileSink,
    private val clock: LinkClock,
    private val wallMs: () -> Long,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    /** The user of this phone need not be asked. */
    private val acceptAll: () -> Boolean,
    private val onChanged: () -> Unit,
) {
    private class Item(
        val peer: String, val id: String, val name: String, val type: String, val size: Long, val sha: ByteArray, val createdMs: Long, val part: File,
    ) {
        var state = State.ASKING
        var failure = Failure.FAILURE_UNSPECIFIED
        var movedMs = createdMs
        var received = 0L
        val offered = HashSet<ControlSession>()
        var told: FileState? = null
        var toldMs = 0L
        var tellDue = false
        val over get() = state in FileRules.FINAL
    }

    private class Asked(val item: Item, val offset: Long, val length: Int, val atMs: Long) {
        var stale = false
    }

    private val store = AtomicTextFile(File(directory, "incoming"))
    private val items = LinkedHashMap<Pair<String, String>, Item>()
    private val active = HashMap<String, ControlSession>()

    /** Sessions whose iPhone knows files, also when it offered none there. */
    private val knows = HashSet<ControlSession>()
    private val asked = HashMap<ControlSession, LinkedHashMap<Long, Asked>>()

    /** Not before this time, after BUSY or during a call. */
    private val pausedUntil = HashMap<ControlSession, Long>()
    private val offers = HashMap<String, ArrayDeque<Long>>()
    private var inCall = false

    init {
        try {
            restore(store.read().orEmpty())
        } catch (_: IOException) {
        }
        directory.listFiles { f -> f.name.endsWith(PART) }?.forEach { f -> if (items.values.none { it.part == f && !it.over }) f.delete() }
    }

    fun list(): List<FileTransfer> = items.values.map { FileTransfer(it.peer, it.id, true, it.name, it.size, it.state, it.received, it.failure) }

    fun states(peer: String): List<FileState> = items.values.filter { it.peer == peer }.map(::message)

    fun has(peer: String, id: String) = (peer to id) in items

    // ------------------------------------------------------------ requests

    fun onOffer(request: LinkRequest) {
        val offer = request.envelope.fileOffer
        val peer = peerTag(request.session.peerStaticKey)
        if (!FileRules.valid(offer)) return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        val known = items[peer to offer.transferId]
        if (known != null) {
            if (known.size != offer.size || !known.sha.contentEquals(offer.sha256.toByteArray())) return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "another file") }
        }
        val item = known ?: take(peer, offer)
        item.offered += request.session
        item.told = message(item)
        item.toldMs = clock.nowMs()
        request.reply(Envelope.newBuilder().setFileState(message(item)))
        pump(peer)
    }

    private fun take(peer: String, offer: FileOffer): Item {
        val now = wallMs()
        val item = Item(
            peer, offer.transferId, FileRules.safeName(offer.name), FileRules.safeType(offer.contentType), offer.size, offer.sha256.toByteArray(), now,
            File(directory, "${peer.take(8)}-${offer.transferId}$PART"),
        )
        item.part.delete()
        val mine = offers.getOrPut(peer) { ArrayDeque() }
        while (mine.isNotEmpty() && clock.nowMs() - mine.first() >= DAY_MS) mine.removeFirst()
        val failure = when {
            items.values.count { it.peer == peer && !it.over } >= FileRules.MAX_WAITING || mine.size >= FileRules.MAX_A_DAY -> Failure.TOO_MANY
            item.size > FileRules.MAX_FILE -> Failure.TOO_LARGE
            sink.freeBytes() < 2 * item.size + FileRules.SPARE_BYTES -> Failure.NO_SPACE
            else -> null
        }
        if (failure != null) {
            item.state = State.FAILED
            item.failure = failure
        } else {
            mine.addLast(clock.nowMs())
            if (acceptAll()) item.state = State.RUNNING
        }
        items[peer to item.id] = item
        while (items.size > MAX_ITEMS) items.remove(items.entries.firstOrNull { it.value.over }?.key ?: break)
        save()
        later(if (item.state == State.ASKING) FileRules.ANSWER_MS else FileRules.REMEMBER_MS) { sweep() }
        onChanged()
        return item
    }

    /** The iPhone knows about files on [session]. */
    fun onKnows(session: ControlSession) {
        knows += session
    }

    /** The iPhone ends it. */
    fun end(peer: String, id: String, state: State) {
        val item = items[peer to id] ?: return
        // It sends this one, so it cannot say that we have it.
        if (!item.over) finish(item, if (state == State.DONE) State.CANCELLED else state)
    }

    // ------------------------------------------------------------ the user of this phone

    fun accept(peer: String, id: String) {
        val item = items[peer to id]?.takeIf { it.state == State.ASKING } ?: return
        item.state = State.RUNNING
        item.movedMs = wallMs()
        changed(item)
        pump(peer)
    }

    fun refuse(peer: String, id: String) {
        items[peer to id]?.takeIf { it.state == State.ASKING }?.let { finish(it, State.REFUSED) }
    }

    fun cancel(peer: String, id: String) {
        items[peer to id]?.takeIf { !it.over }?.let { finish(it, State.CANCELLED) }
    }

    /** No longer worth showing. */
    fun dismiss(peer: String, id: String) {
        if (items[peer to id]?.over == true) {
            items.remove(peer to id)
            save()
            onChanged()
        }
    }

    // ------------------------------------------------------------ sessions

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
        pump(peer)
    }

    fun onClosed(session: ControlSession) {
        asked.remove(session)
        pausedUntil.remove(session)
        knows -= session
        items.values.forEach { it.offered -= session }
        active.values.remove(session)
        // It may have been the Wi-Fi that a transfer ran on.
        pump(peerTag(session.peerStaticKey))
    }

    fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        active.remove(peer)
        items.values.filter { it.peer == peer }.forEach {
            it.part.delete()
            items.remove(peer to it.id)
        }
        save()
        onChanged()
    }

    fun onCalls(live: Boolean) {
        if (inCall == live) return
        inCall = live
        if (!live) active.keys.toList().forEach(::pump)
    }

    // ------------------------------------------------------------ pulling

    private fun pump(peer: String) {
        val now = active[peer] ?: return
        // The iPhone may have moved its messages to Bluetooth (Ping.use): files stay on Wi-Fi where they were offered there.
        val session = now.takeIf { it.kind == TransportKind.TCP }
            ?: items.values.filter { it.peer == peer }.flatMap { it.offered }.firstOrNull { it.kind == TransportKind.TCP && it.isOpen } ?: now
        val item = items.values.firstOrNull {
            it.peer == peer && session in it.offered && (it.state == State.RUNNING || it.state == State.WAITING_FOR_WIFI) && reachable(it, session)
        } ?: return
        if (item.state == State.WAITING_FOR_WIFI) {
            item.state = State.RUNNING
            changed(item)
        }
        if (inCall && session.kind == TransportKind.GATT) return
        val wait = (pausedUntil[session] ?: 0) - clock.nowMs()
        if (wait > 0) {
            later(wait) { pump(peer) }
            return
        }
        val mine = asked.getOrPut(session) { LinkedHashMap() }
        val window = if (inCall || session.kind == TransportKind.GATT) 1 else FileRules.TCP_WINDOW
        while (mine.size < window) {
            val next = mine.values.filter { it.item === item && !it.stale }.maxOfOrNull { it.offset + it.length } ?: item.received
            if (next >= item.size) return
            val length = minOf(FileRules.chunk(session.kind, inCall).toLong(), item.size - next).toInt()
            val pull = FilePull.newBuilder().setTransferId(item.id).setOffset(next).setLength(length)
            val id = session.send(Envelope.newBuilder().setFilePull(pull)) ?: return
            val one = Asked(item, next, length, clock.nowMs())
            mine[id] = one
            later(FileRules.REPLY_MS) { if (asked[session]?.get(id) === one) noReply(session, id) }
        }
    }

    /** Waits for Wi-Fi if it must. */
    private fun reachable(item: Item, session: ControlSession): Boolean {
        if (!FileRules.tooLargeFor(session.kind, item.size)) return true
        if (item.state == State.RUNNING) {
            item.state = State.WAITING_FOR_WIFI
            changed(item)
        }
        return false
    }

    private fun noReply(session: ControlSession, id: Long) {
        // With what was asked behind it, which would not fit any more.
        val item = asked[session]?.remove(id)?.item ?: return
        asked[session]?.values?.removeAll { it.item === item }
        pump(peerTag(session.peerStaticKey))
    }

    fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        val one = asked[session]?.remove(envelope.inReplyTo) ?: return false
        val item = one.item
        if (!one.stale && !item.over) {
            when {
                envelope.hasFileChunk() -> chunk(session, one, envelope.fileChunk)
                envelope.hasError() && envelope.error.code == ProtoError.Code.BUSY -> {
                    asked[session]?.values?.forEach { if (it.item === item) it.stale = true }
                    pausedUntil[session] = clock.nowMs() + FileRules.BUSY_MS
                }
                else -> fail(item, Failure.SOURCE_GONE)
            }
        }
        if (inCall) pausedUntil[session] = maxOf(pausedUntil[session] ?: 0, clock.nowMs() + FileRules.CALL_GAP_MS)
        pump(item.peer)
        return true
    }

    private fun chunk(session: ControlSession, one: Asked, chunk: FileChunk) {
        val item = one.item
        val data = chunk.data
        if (chunk.offset != one.offset || chunk.total != item.size || data.size() !in 1..one.length) return fail(item, Failure.DAMAGED)
        if (one.offset != item.received) return // an answer of a piece that came another way
        try {
            if (item.part.length() != item.received) throw IOException("the part changed")
            FileOutputStream(item.part, true).use(data::writeTo)
        } catch (_: IOException) {
            return fail(item, if (sink.freeBytes() < FileRules.SPARE_BYTES) Failure.NO_SPACE else Failure.STORAGE)
        }
        item.received += data.size()
        item.movedMs = wallMs()
        if (data.size() < one.length) asked[session]?.values?.forEach { if (it.item === item) it.stale = true }
        if (item.received == item.size) complete(item) else tell(item)
        onChanged()
    }

    private fun complete(item: Item) {
        val whole = try {
            sha256(item.part)
        } catch (_: IOException) {
            return fail(item, Failure.STORAGE)
        }
        if (!MessageDigest.isEqual(whole, item.sha)) return fail(item, Failure.DAMAGED)
        try {
            sink.publish(item.part, item.name, item.type)
        } catch (_: IOException) {
            return fail(item, if (sink.freeBytes() < item.size) Failure.NO_SPACE else Failure.STORAGE)
        }
        finish(item, State.DONE)
    }

    // ------------------------------------------------------------ states

    private fun fail(item: Item, why: Failure) {
        item.failure = why
        finish(item, State.FAILED)
    }

    private fun finish(item: Item, state: State) {
        item.state = state
        item.movedMs = wallMs()
        item.part.delete()
        asked.values.forEach { pulls -> pulls.values.forEach { if (it.item === item) it.stale = true } }
        changed(item)
        later(FileRules.REMEMBER_MS) { sweep() }
        pump(item.peer)
    }

    private fun changed(item: Item) {
        save()
        item.toldMs = 0
        tell(item)
        onChanged()
    }

    private fun message(item: Item): FileState =
        FileState.newBuilder().setTransferId(item.id).setState(item.state).setReceived(item.received).setFailure(item.failure).build()

    /** Progress at most once a second; the last one is never left out. */
    private fun tell(item: Item) {
        val session = active[item.peer]?.takeIf { it in item.offered || it in knows } ?: return
        val now = message(item)
        if (now == item.told) return
        val wait = item.toldMs + TELL_MS - clock.nowMs()
        if (item.toldMs != 0L && wait > 0) {
            if (item.tellDue) return
            item.tellDue = true
            later(wait) {
                item.tellDue = false
                tell(item)
            }
            return
        }
        item.told = now
        item.toldMs = clock.nowMs()
        session.send(Envelope.newBuilder().setFileState(now))
    }

    /** What nobody answered or finished, and what was over long ago. */
    fun sweep() {
        val now = wallMs()
        for (item in items.values.toList()) {
            when {
                item.over -> if (now - item.movedMs >= FileRules.REMEMBER_MS || now < item.movedMs - DAY_MS) {
                    items.remove(item.peer to item.id)
                    save()
                    onChanged()
                }
                item.state == State.ASKING -> if (now - item.createdMs >= FileRules.ANSWER_MS) finish(item, State.EXPIRED)
                now - item.movedMs >= FileRules.IDLE_MS -> finish(item, State.EXPIRED)
            }
        }
        if (items.isNotEmpty() && !sweeping) {
            sweeping = true
            later(FileRules.ANSWER_MS) {
                sweeping = false
                sweep()
            }
        }
    }

    private var sweeping = false

    private fun save() = try {
        store.write(
            listOf(HEADER) + items.values.map {
                listOf(it.peer, it.id, it.size, base64Url(it.sha), it.state.number, it.failure.number, it.createdMs, it.movedMs, base64Url(it.name.toByteArray()), it.type).joinToString("\t")
            },
        )
    } catch (_: IOException) {
        // It goes on from memory; after a restart the iPhone offers it again.
    }

    private fun restore(lines: List<String>) {
        if (lines.firstOrNull() != HEADER) return
        for (line in lines.drop(1)) {
            val f = line.split('\t')
            if (f.size != 10 || !FileRules.validId(f[1])) continue
            val sha = fromBase64Url(f[3])?.takeIf { it.size == 32 } ?: continue
            val name = fromBase64Url(f[8])?.toString(Charsets.UTF_8) ?: continue
            val item = Item(f[0], f[1], FileRules.safeName(name), FileRules.safeType(f[9]), f[2].toLongOrNull() ?: continue, sha, f[6].toLongOrNull() ?: continue, File(directory, "${f[0].take(8)}-${f[1]}$PART"))
            item.state = State.forNumber(f[4].toIntOrNull() ?: continue) ?: continue
            item.failure = Failure.forNumber(f[5].toIntOrNull() ?: 0) ?: Failure.FAILURE_UNSPECIFIED
            item.movedMs = f[7].toLongOrNull() ?: continue
            item.received = if (item.over) (if (item.state == State.DONE) item.size else 0) else item.part.length()
            if (item.received > item.size) {
                item.part.delete()
                item.received = 0
            }
            items[item.peer to item.id] = item
            // Whole, but its check was cut off.
            if (!item.over && item.received == item.size && item.state != State.ASKING) later(0) { if (!item.over) complete(item) }
        }
        if (items.isNotEmpty()) later(0) { sweep() }
    }

    companion object {
        const val TELL_MS = 1_000L
        private const val DAY_MS = 24 * 3_600_000L
        private const val MAX_ITEMS = 200
        private const val HEADER = "simbridge-files-in-1"
        private const val PART = ".part"

        fun sha256(file: File): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest()
        }
    }
}
