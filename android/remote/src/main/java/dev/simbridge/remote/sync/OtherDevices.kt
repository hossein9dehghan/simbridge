package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.Elsewhere
import dev.simbridge.protocol.v1.ElsewhereRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SmsReceived
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.RowId
import dev.simbridge.remote.store.RowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * What the user does on the other devices that are paired with the same SIM phone (several.md): a text sent there is here at once, a conversation read there is read
 * here, with its notification. On [scope]'s single thread.
 */
class OtherDevices(
    private val scope: CoroutineScope,
    private val link: PhoneLink,
    private val messages: MessageStore,
    private val messageSync: MessageSync,
    private val rows: RowSync,
) {
    var announcer: Announcer = Announcer.None

    /** On every new active session. */
    fun connected() {
        scope.launch {
            try {
                link.request(Envelope.newBuilder().setElsewhereRequest(ElsewhereRequest.getDefaultInstance()))
                rows.relays = true
            } catch (e: LinkFailure) {
                // An older SIM phone: read here stays here unless it may mark it read there.
                if (e.isRemote(ProtoError.Code.UNSUPPORTED)) rows.relays = false
            }
        }
    }

    /** Throws when it could not be stored. It needs no Ack: what is lost comes with the history and the rows. */
    suspend fun receive(news: Elsewhere) {
        if (news.hasSent()) messageSync.ingest(SmsReceived.newBuilder().setMessage(news.sent).build())
        if (news.hasRead()) {
            val read = news.read
            val ids = messages.unreadUpTo(
                read.threadId, read.sms.takeIf { read.hasSms() }?.let { RowId(it.id, it.dateMs) }, read.mms.takeIf { read.hasMms() }?.let { RowId(it.id, it.dateMs) },
            )
            if (ids.isEmpty()) return
            messages.markMessagesRead(ids)
            announcer.clear(RowKind.SMS, ids)
        }
    }
}
