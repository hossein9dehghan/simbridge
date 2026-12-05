package dev.simbridge.remote.sync

import com.google.protobuf.ByteString
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FileList
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.FilesRequest
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readMany
import dev.simbridge.remote.store.readText
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

/** One file on its way between the phones, or just arrived. */
data class FileTransfer(
    val id: String,
    /** From the SIM phone to this one. */
    val incoming: Boolean,
    val name: String,
    val type: String,
    val size: Long,
    val sha256: String,
    val state: State,
    val failure: Failure? = null,
    val received: Long = 0,
    val createdAtMs: Long,
    val movedAtMs: Long,
    /** Where it was stored for the user (Downloads/SimBridge), as Android named it. */
    val savedName: String? = null,
    /** Its end has not been told to the phone yet. */
    val needsTelling: Boolean = false,
) {
    enum class State {
        /** To the phone: not offered there yet. */
        QUEUED, ASKING, WAITING_FOR_WIFI, RUNNING, DONE, REFUSED, CANCELLED, FAILED, EXPIRED;

        val isOver get() = this == DONE || this == REFUSED || this == CANCELLED || this == FAILED || this == EXPIRED

        val message: FileState.State
            get() = when (this) {
                QUEUED, ASKING -> FileState.State.ASKING
                WAITING_FOR_WIFI -> FileState.State.WAITING_FOR_WIFI
                RUNNING -> FileState.State.RUNNING
                DONE -> FileState.State.DONE
                REFUSED -> FileState.State.REFUSED
                CANCELLED -> FileState.State.CANCELLED
                FAILED -> FileState.State.FAILED
                EXPIRED -> FileState.State.EXPIRED
            }

        companion object {
            fun of(s: FileState.State): State? = when (s) {
                FileState.State.ASKING -> ASKING
                FileState.State.WAITING_FOR_WIFI -> WAITING_FOR_WIFI
                FileState.State.RUNNING -> RUNNING
                FileState.State.DONE -> DONE
                FileState.State.REFUSED -> REFUSED
                FileState.State.CANCELLED -> CANCELLED
                FileState.State.FAILED -> FAILED
                FileState.State.EXPIRED -> EXPIRED
                else -> null
            }
        }
    }

    enum class Failure {
        TOO_LARGE, NO_SPACE, DAMAGED, SOURCE_GONE, STORAGE, TOO_MANY, OTHER;

        val message: FileState.Failure
            get() = when (this) {
                TOO_LARGE -> FileState.Failure.TOO_LARGE
                NO_SPACE -> FileState.Failure.NO_SPACE
                DAMAGED -> FileState.Failure.DAMAGED
                SOURCE_GONE -> FileState.Failure.SOURCE_GONE
                STORAGE -> FileState.Failure.STORAGE
                TOO_MANY -> FileState.Failure.TOO_MANY
                OTHER -> FileState.Failure.FAILURE_UNSPECIFIED
            }

        companion object {
            fun of(f: FileState.Failure): Failure? = when (f) {
                FileState.Failure.FAILURE_UNSPECIFIED -> null
                FileState.Failure.TOO_LARGE -> TOO_LARGE
                FileState.Failure.NO_SPACE -> NO_SPACE
                FileState.Failure.DAMAGED -> DAMAGED
                FileState.Failure.SOURCE_GONE -> SOURCE_GONE
                FileState.Failure.STORAGE -> STORAGE
                FileState.Failure.TOO_MANY -> TOO_MANY
                else -> OTHER
            }
        }
    }

    val isOver get() = state.isOver
    val fraction get() = if (size > 0) minOf(1.0, received.toDouble() / size) else 0.0
}

/** Where a file that arrived whole goes for the user: Android's Downloads. Blocking. Null: it could not be stored. */
fun interface FileShelf {
    fun store(file: File, name: String, type: String): String?
}

/**
 * Files between the two phones (files.md), as the iPhone's FileTransfers: always begun by a user and accepted by the other phone's user; only the receiver asks for bytes.
 * The list is kept encrypted with the store, the bytes in this app's storage until they are whole. Nothing here logs: not a name, not a size. On [scope]'s single thread.
 */
class FileTransfers(
    private val scope: CoroutineScope,
    private val link: PhoneLink,
    private val db: PhoneDb,
    private val disk: FileDisk,
    private val timing: Timing = Timing(),
    private val now: () -> Long = System::currentTimeMillis,
    /** For the copying and the hashing of large files. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    class Timing(
        val retryMs: Long = 3_000,
        val busyMs: Long = 2_000,
        /** During a call, between an answer and the next question. */
        val callGapMs: Long = 100,
        val answerMs: Long = 30_000,
    )

    enum class AddProblem { TOO_LARGE, EMPTY, UNREADABLE, NO_SPACE, TOO_MANY, NOT_KEPT }

    data class State(
        /** Newest first. */
        val transfers: List<FileTransfer> = emptyList(),
        /** The phone's app does not know files yet. */
        val needsUpdate: Boolean = false,
        /** Copies are being made. */
        val preparing: Int = 0,
        /** Over Bluetooth, and a call is live. */
        val blockedByCall: Boolean = false,
    ) {
        val waiting get() = transfers.filter { it.incoming && it.state == FileTransfer.State.ASKING }
        val underWay get() = transfers.filter { !it.isOver && !(it.incoming && it.state == FileTransfer.State.ASKING) }
        val over get() = transfers.filter { it.isOver }
    }

    private val states = MutableStateFlow(State(load()))
    val state: StateFlow<State> get() = states

    /** Where a file that came whole goes. Set by the app. */
    var shelf: FileShelf = FileShelf { _, _, _ -> null }

    /** A call lives on the SIM phone or here. Set by the app. */
    var inCall: () -> Boolean = { false }

    /** A file waits for the user's yes. */
    var onOffered: (FileTransfer) -> Unit = {}
    var onArrived: (FileTransfer) -> Unit = {}

    /** Nobody needs to be told about it any more. */
    var onSettled: (String) -> Unit = {}

    private val offeredOn = HashMap<String, Long>()
    private val answering = HashMap<Long, Int>()
    private var pump: Job? = null
    private var sessionJob: Job? = null
    private var notBefore = 0L
    private var generation = 0
    private var swept = false

    private val transfers get() = states.value.transfers
    private fun find(id: String) = transfers.firstOrNull { it.id == id }

    private fun change(id: String, body: FileTransfer.() -> FileTransfer) {
        states.value = states.value.copy(transfers = transfers.map { if (it.id == id) it.body() else it })
    }

    // ------------------------------------------------------------ the list

    private fun load(): List<FileTransfer> = try {
        db.value(KEY)?.let { data ->
            unpack(data) {
                readMany {
                    FileTransfer(
                        readText(), readInt() == 1, readText(), readText(), readLong(), readText(), FileTransfer.State.valueOf(readText()),
                        readText().takeIf { it.isNotEmpty() }?.let(FileTransfer.Failure::valueOf), readLong(), readLong(), readLong(),
                        readText().takeIf { it.isNotEmpty() }, readInt() == 1,
                    )
                }
            }
        }.orEmpty().map { if (it.incoming && !it.isOver) it.copy(received = minOf(disk.received(it.id), it.size)) else it }
    } catch (_: Exception) {
        emptyList()
    }

    private fun save() = db.setValue(KEY, pack {
        writeInt(transfers.size)
        for (t in transfers) {
            writeText(t.id)
            writeInt(if (t.incoming) 1 else 0)
            writeText(t.name)
            writeText(t.type)
            writeLong(t.size)
            writeText(t.sha256)
            writeText(t.state.name)
            writeText(t.failure?.name.orEmpty())
            writeLong(t.received)
            writeLong(t.createdAtMs)
            writeLong(t.movedAtMs)
            writeText(t.savedName.orEmpty())
            writeInt(if (t.needsTelling) 1 else 0)
        }
    })

    private fun sweep() {
        val now = now()
        for (t in transfers) if (!t.isOver && now - t.movedAtMs > FileRules.IDLE_MS) end(t.id, FileTransfer.State.EXPIRED, tell = t.state != FileTransfer.State.QUEUED)
        val over = transfers.filter { it.isOver && !it.needsTelling }
        if (over.size > KEPT) {
            val dropped = over.drop(KEPT).map { it.id }.toSet()
            states.value = states.value.copy(transfers = transfers.filter { it.id !in dropped })
            save()
        }
        if (!swept) {
            swept = true
            disk.sweep(transfers.filter { !it.isOver }.map { it.id }.toSet())
        }
    }

    // ------------------------------------------------------------ the user

    /** A copy is made and hashed first, not on the engines' thread; then it is offered, now or at the next connection. */
    suspend fun add(source: () -> InputStream?, name: String, type: String): AddProblem? {
        val generation = scope.here {
            if (transfers.count { !it.incoming && !it.isOver } >= FileRules.MOST_WAITING) return@here null
            states.value = states.value.copy(preparing = states.value.preparing + 1)
            generation
        } ?: return AddProblem.TOO_MANY
        val id = UUID.randomUUID().toString()
        val taken = withContext(io) { disk.take(source, id) }
        return scope.here {
            states.value = states.value.copy(preparing = states.value.preparing - 1)
            if (generation != this.generation) {
                disk.drop(id)
                return@here AddProblem.NOT_KEPT
            }
            when (taken) {
                FileDisk.Taken.TooLarge -> AddProblem.TOO_LARGE
                FileDisk.Taken.Empty -> AddProblem.EMPTY
                FileDisk.Taken.Unreadable -> AddProblem.UNREADABLE
                FileDisk.Taken.NoSpace -> AddProblem.NO_SPACE
                is FileDisk.Taken.Ok -> {
                    val at = now()
                    val transfer = FileTransfer(id, false, FileRules.safeName(name), type.take(100), taken.size, hex(taken.sha256), FileTransfer.State.QUEUED, createdAtMs = at, movedAtMs = at)
                    states.value = states.value.copy(transfers = listOf(transfer) + transfers)
                    try {
                        save()
                    } catch (_: Exception) {
                        states.value = states.value.copy(transfers = transfers.filter { it.id != id })
                        disk.drop(id)
                        return@here AddProblem.NOT_KEPT
                    }
                    scope.launch { offer(id) }
                    null
                }
            }
        }
    }

    suspend fun accept(id: String) = scope.here {
        val t = find(id)?.takeIf { it.incoming && it.state == FileTransfer.State.ASKING } ?: return@here
        onSettled(id)
        if (!disk.hasRoom(t.size)) return@here fail(id, FileTransfer.Failure.NO_SPACE)
        change(id) { copy(state = FileTransfer.State.RUNNING, movedAtMs = now()) }
        save()
        startPump()
    }

    suspend fun refuse(id: String) = scope.here {
        if (find(id)?.let { it.incoming && it.state == FileTransfer.State.ASKING } == true) end(id, FileTransfer.State.REFUSED, tell = true)
    }

    suspend fun cancel(id: String) = scope.here {
        val t = find(id)?.takeIf { !it.isOver } ?: return@here
        end(id, FileTransfer.State.CANCELLED, tell = t.state != FileTransfer.State.QUEUED)
    }

    /** From the list only; a stored file stays. */
    suspend fun forget(id: String) = scope.here {
        val t = find(id) ?: return@here
        if (!t.isOver || t.needsTelling) return@here
        states.value = states.value.copy(transfers = transfers.filter { it.id != id })
        save()
    }

    suspend fun forgetAllOver() = scope.here {
        states.value = states.value.copy(transfers = transfers.filter { !it.isOver || it.needsTelling })
        save()
    }

    /** The pairing is over: what has arrived is the user's, the rest goes with the database. */
    fun reset() {
        generation++
        sessionJob?.cancel()
        pump?.cancel()
        pump = null
        offeredOn.clear()
        states.value = State()
        disk.eraseAll()
    }

    // ------------------------------------------------------------ sessions

    /** Wi-Fi if it is open, also while messages are on Bluetooth, otherwise the active one. */
    private val session: Long? get() = link.state.value.let { it.wifiSession ?: it.activeSession }
    private val transport: TransportKind? get() = link.state.value.let { if (it.wifiSession != null) TransportKind.TCP else it.activeKind }
    private val blockedByCall get() = inCall() && transport != TransportKind.TCP
    private val pieceLimit get() = if (inCall()) minOf(FileRules.pieceLimit(transport), FileRules.PIECE_IN_CALL) else FileRules.pieceLimit(transport)

    /** On every new active session. */
    fun connected(active: Long) {
        states.value = states.value.copy(blockedByCall = blockedByCall)
        sessionJob?.cancel()
        sessionJob = scope.launch {
            sweep()
            val files = session ?: active
            // Ends first: the phone then offers nothing that is over here.
            for (id in transfers.filter { it.needsTelling }.map { it.id }) tell(id)
            ask(files)
            // What the phone says by itself comes on the active one.
            if (files != active) ask(active)
            for (id in transfers.reversed().filter { !it.incoming && !it.isOver }.map { it.id }) offer(id)
            startPump()
        }
    }

    /** A call began or ended. */
    fun callsChanged() {
        states.value = states.value.copy(blockedByCall = blockedByCall)
        if (!inCall()) startPump()
    }

    /** What is there to fetch; also tells the phone that this one knows files. */
    private suspend fun ask(session: Long) {
        try {
            val reply = link.requestOnOpen(session, Envelope.newBuilder().setFilesRequest(FilesRequest.getDefaultInstance()), timing.answerMs)
            if (!reply.hasFileList()) return
            states.value = states.value.copy(needsUpdate = false)
            apply(reply.fileList)
        } catch (e: LinkFailure) {
            if (e.isRemote(ProtoError.Code.UNSUPPORTED)) states.value = states.value.copy(needsUpdate = true)
        }
    }

    private fun apply(list: FileList) {
        list.offersList.forEach(::take)
        list.statesList.forEach(::receive)
        // What the phone does not have any more.
        val offered = (list.offersList.map { it.transferId } + list.statesList.map { it.transferId }).toSet()
        for (t in transfers) if (t.incoming && !t.isOver && t.id !in offered) {
            end(t.id, if (t.state == FileTransfer.State.ASKING) FileTransfer.State.EXPIRED else FileTransfer.State.FAILED, FileTransfer.Failure.SOURCE_GONE, tell = false)
        }
    }

    // ------------------------------------------------------------ from the phone

    fun receive(offer: FileOffer) = take(offer)

    private fun take(offer: FileOffer) {
        if (!FileRules.isValid(offer.transferId) || find(offer.transferId) != null) return
        val at = now()
        var t = FileTransfer(
            offer.transferId, true, FileRules.safeName(offer.name), offer.contentType.take(100), offer.size, hex(offer.sha256.toByteArray()), FileTransfer.State.ASKING,
            createdAtMs = at, movedAtMs = at,
        )
        val problem = when {
            offer.size <= 0 || offer.sha256.size() != 32 -> FileTransfer.Failure.OTHER
            offer.size > FileRules.LARGEST -> FileTransfer.Failure.TOO_LARGE
            states.value.waiting.size + states.value.underWay.size >= 4 * FileRules.MOST_WAITING -> FileTransfer.Failure.TOO_MANY
            else -> null
        }
        if (problem != null) t = t.copy(state = FileTransfer.State.FAILED, failure = problem, needsTelling = true)
        states.value = states.value.copy(transfers = listOf(t) + transfers)
        save()
        if (problem == null) onOffered(t) else scope.launch { tell(t.id) }
    }

    /** Where a transfer stands at the phone. */
    fun receive(m: FileState) {
        val t = find(m.transferId)?.takeIf { !it.isOver } ?: return
        val new = FileTransfer.State.of(m.state) ?: return
        if (t.incoming) {
            // Only its end counts: what is here, this phone knows itself. DONE came from here.
            if (new.isOver && new != FileTransfer.State.DONE) end(t.id, new, FileTransfer.Failure.of(m.failure), tell = false)
            return
        }
        if (new.isOver) {
            if (new == FileTransfer.State.DONE) change(t.id) { copy(received = size) }
            return end(t.id, new, FileTransfer.Failure.of(m.failure), tell = false)
        }
        val received = minOf(m.received, t.size)
        change(t.id) { copy(state = new, received = received, movedAtMs = if (received != t.received) now() else movedAtMs) }
        if (new != t.state) save()
    }

    /** The phone asks for a piece of what was offered to it. */
    suspend fun answer(pull: FilePull, message: Incoming) = scope.here {
        val reply = message.reply ?: return@here
        val call = inCall()
        val window = if (message.kind == TransportKind.TCP && !call) 2 else 1
        if (pull.transferId.isEmpty() || pull.mmsPartId != 0L || pull.appId.isNotEmpty() || pull.thumbnail || pull.length < 1 || pull.length > FileRules.pieceLimit(message.kind) ||
            pull.offset > FileRules.LARGEST || (answering[message.session] ?: 0) >= window
        ) return@here message.refuse(ProtoError.Code.INVALID_ARGUMENT)
        if (call && message.kind != TransportKind.TCP) return@here message.refuse(ProtoError.Code.BUSY)
        val t = find(pull.transferId)?.takeIf { !it.incoming && !it.isOver } ?: return@here message.refuse(ProtoError.Code.NOT_FOUND)
        if (pull.offset >= t.size) return@here message.refuse(ProtoError.Code.INVALID_ARGUMENT)
        answering[message.session] = (answering[message.session] ?: 0) + 1
        try {
            val wanted = if (call) minOf(pull.length, FileRules.PIECE_IN_CALL) else pull.length
            val length = minOf(wanted.toLong(), t.size - pull.offset).toInt()
            val data = withContext(io) { disk.read(t.id, pull.offset, length) }
            if (data == null || data.size != length) {
                message.refuse(ProtoError.Code.NOT_FOUND)
                return@here fail(t.id, FileTransfer.Failure.SOURCE_GONE)
            }
            reply(Envelope.newBuilder().setFileChunk(FileChunk.newBuilder().setOffset(pull.offset).setData(ByteString.copyFrom(data)).setTotal(t.size)))
            val current = find(t.id)?.takeIf { !it.isOver } ?: return@here
            // Asked for, so it has what is before.
            if (current.state != FileTransfer.State.RUNNING) {
                change(t.id) { copy(state = FileTransfer.State.RUNNING) }
                save()
            }
            change(t.id) { copy(received = maxOf(received, pull.offset), movedAtMs = now()) }
        } finally {
            val left = (answering[message.session] ?: 1) - 1
            if (left <= 0) answering.remove(message.session) else answering[message.session] = left
        }
    }

    // ------------------------------------------------------------ to the phone

    private suspend fun offer(id: String) {
        val session = session ?: return
        if (states.value.needsUpdate || offeredOn[id] == session) return
        val t = find(id)?.takeIf { !it.incoming && !it.isOver } ?: return
        offeredOn[id] = session
        val offer = FileOffer.newBuilder().setTransferId(t.id).setName(t.name).setContentType(t.type).setSize(t.size).setSha256(ByteString.copyFrom(unhex(t.sha256)))
        try {
            val reply = link.requestOnOpen(session, Envelope.newBuilder().setFileOffer(offer), timing.answerMs)
            if (!reply.hasFileState()) return
            if (find(id)?.state == FileTransfer.State.QUEUED) {
                change(id) { copy(state = FileTransfer.State.ASKING, movedAtMs = now()) }
                save()
            }
            receive(reply.fileState)
        } catch (e: LinkFailure) {
            when {
                e.isRemote(ProtoError.Code.UNSUPPORTED) -> states.value = states.value.copy(needsUpdate = true)
                e.isRemote(ProtoError.Code.BUSY) -> again(id, session)
                e.kind == LinkFailure.Kind.REMOTE -> fail(id, FileTransfer.Failure.OTHER, tell = false)
                else -> {
                    // The next session offers it again.
                    if (offeredOn[id] == session) offeredOn.remove(id)
                    if (this.session == session) again(id, session)
                }
            }
        }
    }

    private fun again(id: String, session: Long) {
        offeredOn.remove(id)
        scope.launch {
            delay(timing.retryMs)
            if (this@FileTransfers.session == session) offer(id)
        }
    }

    // ------------------------------------------------------------ pulling

    private fun canMove(t: FileTransfer) = session != null && (transport == TransportKind.TCP || t.size <= FileRules.LARGEST_OVER_BLUETOOTH)

    private fun next(): FileTransfer? = transfers.lastOrNull { it.incoming && (it.state == FileTransfer.State.RUNNING || it.state == FileTransfer.State.WAITING_FOR_WIFI) && canMove(it) }

    private fun startPump() {
        // What is too large for Bluetooth says so while only that is there.
        if (session != null) for (t in transfers) if (t.incoming) {
            if (t.state == FileTransfer.State.RUNNING && !canMove(t)) change(t.id) { copy(state = FileTransfer.State.WAITING_FOR_WIFI) }
            if (t.state == FileTransfer.State.WAITING_FOR_WIFI && canMove(t)) change(t.id) { copy(state = FileTransfer.State.RUNNING) }
        }
        if (pump != null || next() == null || blockedByCall) return
        val generation = generation
        pump = scope.launch {
            while (generation == this@FileTransfers.generation) {
                val t = next() ?: break
                if (!fetch(t.id)) break
            }
            if (generation != this@FileTransfers.generation) return@launch
            pump = null
            save()
            // A session may have come while the last piece gave up.
            if (next() == null || blockedByCall) return@launch
            delay(timing.retryMs)
            startPump()
        }
    }

    /** Until the file is whole or over. False: not now. */
    private suspend fun fetch(id: String): Boolean {
        while (true) {
            val t = find(id)?.takeIf { it.state == FileTransfer.State.RUNNING } ?: return true
            if (!canMove(t)) return true
            if (t.received >= t.size) {
                finish(t)
                return true
            }
            val session = session ?: return false
            if (blockedByCall) return false
            val wait = notBefore - now()
            if (wait > 0) delay(wait)
            val length = minOf(pieceLimit.toLong(), t.size - t.received).toInt()
            val pull = FilePull.newBuilder().setTransferId(id).setOffset(t.received).setLength(length)
            val chunk = try {
                val reply = link.requestOnOpen(session, Envelope.newBuilder().setFilePull(pull), timing.answerMs)
                if (inCall()) notBefore = now() + timing.callGapMs
                if (!reply.hasFileChunk() || reply.fileChunk.offset != t.received || reply.fileChunk.data.size() > length) {
                    fail(id, FileTransfer.Failure.DAMAGED)
                    return true
                }
                reply.fileChunk
            } catch (e: LinkFailure) {
                if (inCall()) notBefore = now() + timing.callGapMs
                when {
                    e.isRemote(ProtoError.Code.BUSY) -> {
                        notBefore = now() + timing.busyMs
                        delay(timing.retryMs)
                        continue
                    }
                    e.isRemote(ProtoError.Code.NOT_FOUND) -> {
                        fail(id, FileTransfer.Failure.SOURCE_GONE, tell = false)
                        return true
                    }
                    e.isRemote(ProtoError.Code.UNSUPPORTED) || e.isRemote(ProtoError.Code.PERMISSION_DENIED) -> {
                        fail(id, FileTransfer.Failure.SOURCE_GONE)
                        return true
                    }
                    e.kind == LinkFailure.Kind.REMOTE -> {
                        fail(id, FileTransfer.Failure.DAMAGED)
                        return true
                    }
                    e.kind == LinkFailure.Kind.NOT_CONNECTED -> return false
                    else -> {
                        delay(timing.retryMs)
                        continue
                    }
                }
            }
            if (find(id)?.state != FileTransfer.State.RUNNING) return true
            if (chunk.data.isEmpty || chunk.total != t.size || t.received + chunk.data.size() > t.size) {
                fail(id, FileTransfer.Failure.DAMAGED)
                return true
            }
            try {
                disk.append(id, chunk.data.toByteArray(), t.received)
            } catch (_: Exception) {
                fail(id, if (disk.hasRoom(0)) FileTransfer.Failure.STORAGE else FileTransfer.Failure.NO_SPACE)
                return true
            }
            change(id) { copy(received = t.received + chunk.data.size(), movedAtMs = now()) }
        }
    }

    private suspend fun finish(t: FileTransfer) {
        val generation = generation
        val stored: Pair<Boolean, String?> = withContext(io) {
            val file = disk.whole(t.id, t.size, unhex(t.sha256)) ?: return@withContext false to null
            true to shelf.store(file, t.name, t.type)
        }
        if (generation != this.generation) return
        when {
            !stored.first -> fail(t.id, FileTransfer.Failure.DAMAGED)
            stored.second == null -> fail(t.id, FileTransfer.Failure.STORAGE)
            else -> {
                change(t.id) { copy(savedName = stored.second) }
                end(t.id, FileTransfer.State.DONE, tell = true)
                find(t.id)?.let(onArrived)
            }
        }
    }

    // ------------------------------------------------------------ ends

    private fun fail(id: String, failure: FileTransfer.Failure, tell: Boolean = true) = end(id, FileTransfer.State.FAILED, failure, tell)

    private fun end(id: String, state: FileTransfer.State, failure: FileTransfer.Failure? = null, tell: Boolean) {
        if (find(id)?.isOver != false) return
        change(id) { copy(state = state, failure = failure, movedAtMs = now(), needsTelling = tell) }
        onSettled(id)
        disk.drop(id)
        save()
        if (tell) scope.launch { tell(id) }
    }

    /** Until the phone knows; again on the next session. */
    private suspend fun tell(id: String) {
        val session = session ?: return
        val t = find(id)?.takeIf { it.needsTelling } ?: return
        val end = FileState.newBuilder().setTransferId(id).setState(t.state.message).setFailure(t.failure?.message ?: FileState.Failure.FAILURE_UNSPECIFIED)
        try {
            link.requestOnOpen(session, Envelope.newBuilder().setFilesRequest(FilesRequest.newBuilder().setEnd(end)), timing.answerMs)
        } catch (e: LinkFailure) {
            // Refused: it does not know it any more, and needs to know nothing.
            if (e.kind != LinkFailure.Kind.REMOTE) return
        }
        if (find(id) == null) return
        change(id) { copy(needsTelling = false) }
        save()
    }

    companion object {
        private const val KEY = "files"
        private const val KEPT = 60

        fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it) }
        fun unhex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
