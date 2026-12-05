package dev.simbridge.link.files

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.FileState.State

/** The numbers of `files.md`, and what may be taken from an offer. No Android types. */
internal object FileRules {
    const val TCP_CHUNK = 64 * 1024
    const val GATT_CHUNK = 4 * 1024
    const val CALL_CHUNK = 16 * 1024
    const val CALL_GAP_MS = 100L
    const val TCP_WINDOW = 2
    const val BUSY_MS = 2_000L

    const val MAX_FILE = 1L shl 30
    const val MAX_GATT_FILE = 1L shl 20
    const val MAX_WAITING = 20
    const val MAX_A_DAY = 200
    const val SPARE_BYTES = 200L shl 20

    const val ANSWER_MS = 10 * 60_000L
    const val IDLE_MS = 24 * 3_600_000L
    const val REMEMBER_MS = 3_600_000L
    const val REPLY_MS = 30_000L
    const val MAX_NAME = 120

    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val FORBIDDEN = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val TYPE = Regex("[A-Za-z0-9!#$&^_.+-]{1,64}/[A-Za-z0-9!#$&^_.+-]{1,64}")

    val FINAL = setOf(State.DONE, State.REFUSED, State.CANCELLED, State.FAILED, State.EXPIRED)

    /** How an iPhone may end a transfer. */
    val ENDS = FINAL

    fun validId(id: String) = ID.matches(id)

    fun valid(offer: FileOffer) =
        validId(offer.transferId) && offer.size >= 1 && offer.sha256.size() == 32 && offer.name.isNotBlank() && offer.name.length <= 1024 && offer.contentType.length <= 200

    /** Only a name: nothing in it can lead anywhere else. */
    fun safeName(name: String): String {
        val last = name.substringAfterLast('/').substringAfterLast('\\')
        val clean = buildString {
            for (c in last) append(if (c.isISOControl() || c in FORBIDDEN || Character.getType(c) == Character.FORMAT.toInt()) '_' else c)
        }.trim().trimStart('.').trimEnd('.', ' ')
        val cut = if (clean.length <= MAX_NAME) clean else shorten(clean)
        return cut.ifBlank { "file" }
    }

    /** The ending stays: without it nothing opens the file. */
    private fun shorten(name: String): String {
        val ending = name.substringAfterLast('.', "").takeIf { it.length in 1..12 }?.let { ".$it" }.orEmpty()
        return whole(name.take(MAX_NAME - ending.length)) + ending
    }

    private fun whole(text: String) = if (text.isNotEmpty() && text.last().isHighSurrogate()) text.dropLast(1) else text

    fun safeType(type: String) = if (TYPE.matches(type)) type.lowercase() else "application/octet-stream"

    fun chunk(kind: TransportKind, inCall: Boolean) = when {
        kind == TransportKind.GATT -> GATT_CHUNK
        inCall -> CALL_CHUNK
        else -> TCP_CHUNK
    }

    fun tooLargeFor(kind: TransportKind, size: Long) = kind == TransportKind.GATT && size > MAX_GATT_FILE
}

/** A transfer as the app's screen may show it: a file name, but nothing of what is in it. */
class FileTransfer internal constructor(
    /** [dev.simbridge.link.store.PairedPhone.id] */
    val phone: String,
    val id: String,
    val incoming: Boolean,
    val name: String,
    val size: Long,
    val state: State,
    val moved: Long,
    val failure: FileState.Failure,
) {
    val over get() = state in FileRules.FINAL
    override fun toString() = "FileTransfer(redacted)"
}
