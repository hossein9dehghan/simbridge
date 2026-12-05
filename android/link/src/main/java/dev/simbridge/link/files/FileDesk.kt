package dev.simbridge.link.files

import com.google.protobuf.ByteString
import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FileList
import dev.simbridge.protocol.v1.FilePull
import java.io.IOException
import dev.simbridge.protocol.v1.Error as ProtoError

/** What else can be pulled, by whom. Blocking; null: no such thing. Throws SecurityException without a permission. */
internal interface PullSource {
    /** Largest whole that is given over GATT. */
    val gattLimit: Long
    fun open(peer: String, pull: FilePull): Blob?
}

/**
 * Files between the phones and everything that is pulled in pieces (`files.md`). Runs on a thread of its own: disks are slow, and calls
 * must not wait. Its [RequestDesk] methods come from the hub's thread and only hand over.
 */
internal class FileDesk(
    private val incoming: IncomingFiles,
    private val outgoing: OutgoingFiles,
    /** For `mms_part_id` and `app_id`. */
    private val parts: PullSource?,
    private val icons: PullSource?,
    /** Runs an action on the files' thread; its exceptions end only itself. */
    private val post: (() -> Unit) -> Unit,
) : RequestDesk {
    override val kind = Envelope.PayloadCase.FILE_PULL
    override val kinds = setOf(Envelope.PayloadCase.FILE_PULL, Envelope.PayloadCase.FILE_OFFER, Envelope.PayloadCase.FILES_REQUEST)

    @Volatile
    private var inCall = false

    override fun onRequest(request: LinkRequest) = post {
        try {
            when (request.envelope.payloadCase) {
                Envelope.PayloadCase.FILE_OFFER -> incoming.onOffer(request)
                Envelope.PayloadCase.FILES_REQUEST -> files(request)
                else -> pull(request)
            }
        } catch (_: Exception) {
            request.error(ProtoError.Code.INTERNAL) // may quote a name
        }
    }

    private fun files(request: LinkRequest) {
        val peer = peerTag(request.session.peerStaticKey)
        val wish = request.envelope.filesRequest
        if (wish.hasEnd()) {
            val end = wish.end
            when {
                !FileRules.validId(end.transferId) || end.state !in FileRules.ENDS -> return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
                outgoing.has(peer, end.transferId) -> outgoing.end(peer, end.transferId, end.state, end.failure)
                incoming.has(peer, end.transferId) -> incoming.end(peer, end.transferId, end.state)
                else -> return run { request.error(ProtoError.Code.NOT_FOUND) }
            }
        }
        outgoing.onAsked(request.session)
        incoming.onKnows(request.session)
        val list = FileList.newBuilder().addAllOffers(outgoing.offers(peer)).addAllStates(outgoing.states(peer)).addAllStates(incoming.states(peer))
        request.reply(Envelope.newBuilder().setFileList(list))
    }

    private fun pull(request: LinkRequest) {
        val pull = request.envelope.filePull
        val kind = request.session.kind
        val peer = peerTag(request.session.peerStaticKey)
        val sources = listOf(pull.transferId.isNotEmpty(), pull.mmsPartId != 0L, pull.appId.isNotEmpty()).count { it }
        val whole = pull.thumbnail || pull.appId.isNotEmpty()
        if (sources != 1 || pull.offset < 0 || (!whole && pull.length !in 1..FileRules.chunk(kind, false)) || (whole && pull.offset != 0L) || (pull.thumbnail && pull.mmsPartId == 0L)) {
            return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        }
        if (inCall && kind == TransportKind.GATT) return run { request.error(ProtoError.Code.BUSY) }
        val fewer = if (whole) pull else pull.toBuilder().setLength(minOf(pull.length, FileRules.chunk(kind, inCall))).build()
        val (blob, limit) = try {
            when {
                pull.transferId.isNotEmpty() -> outgoing.read(peer, pull.transferId, pull.offset, fewer.length) to FileRules.MAX_GATT_FILE
                pull.mmsPartId != 0L -> parts?.open(peer, fewer) to (parts?.gattLimit ?: 0)
                else -> icons?.open(peer, fewer) to (icons?.gattLimit ?: 0)
            }
        } catch (_: SecurityException) {
            return run { request.error(ProtoError.Code.PERMISSION_DENIED) }
        }
        when {
            blob == null -> request.error(ProtoError.Code.NOT_FOUND)
            kind == TransportKind.GATT && blob.total > limit -> request.error(ProtoError.Code.BUSY)
            pull.offset > blob.total || (pull.offset == blob.total && blob.total > 0) -> request.error(ProtoError.Code.INVALID_ARGUMENT, "offset")
            else -> {
                val bytes = try {
                    blob.read()
                } catch (_: IOException) {
                    return run { request.error(ProtoError.Code.NOT_FOUND) }
                }
                request.reply(Envelope.newBuilder().setFileChunk(FileChunk.newBuilder().setOffset(pull.offset).setData(ByteString.copyFrom(bytes)).setTotal(blob.total)))
            }
        }
    }

    override fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        // Only FilePull is ever sent here that has an answer, and whose answer it is, is known only on the other thread.
        post { incoming.onResponse(session, envelope) }
        return envelope.hasFileChunk()
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = post {
        outgoing.onActiveChanged(peerStaticKey, session)
        incoming.onActiveChanged(peerStaticKey, session)
    }

    override fun onClosed(session: ControlSession) = post {
        outgoing.onClosed(session)
        incoming.onClosed(session)
    }

    override fun onUnpaired(peerStaticKey: ByteArray) = post {
        outgoing.onUnpaired(peerStaticKey)
        incoming.onUnpaired(peerStaticKey)
    }

    override fun onCalls(live: Boolean) {
        inCall = live
        post { incoming.onCalls(live) }
    }
}
