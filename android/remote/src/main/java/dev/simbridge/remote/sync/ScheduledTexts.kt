package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.ScheduleSms
import dev.simbridge.protocol.v1.ScheduledList
import dev.simbridge.protocol.v1.ScheduledRequest
import dev.simbridge.protocol.v1.ScheduledSms
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readMany
import dev.simbridge.remote.store.readText
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/** A text that the SIM phone sends at a time (scheduled.md). */
data class ScheduledText(
    /** `client_message_id`, also of the text that it becomes. */
    val id: String, val thread: Long, val address: String, val text: String, val subscription: Int, val sendAtMs: Long, val state: State,
) {
    enum class State {
        /** Handed to the phone, which has not answered yet. The same id again is safe. */
        UNCONFIRMED, WAITING,

        /** The phone was off too long. */
        MISSED,

        /** The phone could not send it: no permission, or no such SIM. */
        FAILED,

        /** The phone does not know it any more, or did not take it. */
        LOST;

        val isOver get() = this == MISSED || this == FAILED || this == LOST
    }
}

/** Texts that the SIM phone sends later, also when this one is away. The phone's list is the truth. On [scope]'s single thread. */
class ScheduledTexts(private val scope: CoroutineScope, private val link: PhoneLink, private val db: PhoneDb, private val messages: MessageStore, private val now: () -> Long = System::currentTimeMillis) {
    enum class Problem {
        NOT_CONNECTED, TOO_MANY, INVALID, NOT_ALLOWED, NEEDS_UPDATE, GONE,

        /** It is on its way to being sent. */
        TOO_LATE,
    }

    private val list = MutableStateFlow(load())

    /** The next first. */
    val texts: StateFlow<List<ScheduledText>> get() = list

    /** Android gives no exact times there. */
    val inexact = MutableStateFlow(false)
    val needsUpdate = MutableStateFlow(false)
    var patience: suspend () -> Unit = {}
    private var session = 0L
    private val sending = HashSet<String>()

    private fun load(): List<ScheduledText> = db.value(KEY)?.let {
        unpack(it) { readMany { ScheduledText(readText(), readLong(), readText(), readText(), readInt(), readLong(), ScheduledText.State.valueOf(readText())) } }
    }.orEmpty()

    private fun keep(texts: List<ScheduledText>) {
        val sorted = texts.sortedBy { it.sendAtMs }
        db.setValue(KEY, pack {
            writeInt(sorted.size)
            sorted.forEach {
                writeText(it.id)
                writeLong(it.thread)
                writeText(it.address)
                writeText(it.text)
                writeInt(it.subscription)
                writeLong(it.sendAtMs)
                writeText(it.state.name)
            }
        })
        list.value = sorted
    }

    // ------------------------------------------------------------ the user

    /** Null: the phone has it, or will be asked again whether it has. */
    suspend fun add(text: String, address: String, thread: Long, subscription: Int, atMs: Long): Problem? = scope.here {
        patience()
        val new = ScheduledText(UUID.randomUUID().toString(), thread, Addresses.cleaned(address), text, subscription, atMs, ScheduledText.State.UNCONFIRMED)
        keep(list.value + new)
        // Refused, so nothing of it stays.
        send(new)?.also { keep(list.value.filter { it.id != new.id }) }
    }

    /** Null: cancelled, or nothing was left to cancel. */
    suspend fun cancel(id: String): Problem? = scope.here {
        val text = list.value.firstOrNull { it.id == id } ?: return@here null
        if (text.state.isOver) {
            keep(list.value.filter { it.id != id })
            return@here null
        }
        patience()
        try {
            val reply = link.request(Envelope.newBuilder().setScheduledRequest(ScheduledRequest.newBuilder().setAction(ScheduledRequest.Action.CANCEL).setClientMessageId(id)))
            if (!reply.hasScheduledList()) return@here Problem.NEEDS_UPDATE
            apply(reply.scheduledList, whole = false)
            if (reply.scheduledList.messagesList.any { it.clientMessageId == id && it.state == ScheduledSms.State.HANDED_OVER }) Problem.TOO_LATE else null
        } catch (e: LinkFailure) {
            if (e.isRemote(ProtoError.Code.NOT_FOUND)) {
                keep(list.value.filter { it.id != id })
                null
            } else {
                problem(e)
            }
        }
    }

    // ------------------------------------------------------------ the phone

    fun connected() {
        scope.launch {
            for (text in list.value.filter { it.state == ScheduledText.State.UNCONFIRMED }) {
                val problem = send(text)
                if (problem != null && problem != Problem.NOT_CONNECTED) set(text.id) { it.copy(state = ScheduledText.State.LOST) }
            }
            try {
                val reply = link.request(Envelope.newBuilder().setScheduledRequest(ScheduledRequest.newBuilder().setAction(ScheduledRequest.Action.GET)))
                if (!reply.hasScheduledList()) return@launch
                needsUpdate.value = false
                apply(reply.scheduledList, whole = true)
            } catch (e: LinkFailure) {
                if (e.isRemote(ProtoError.Code.UNSUPPORTED)) needsUpdate.value = true
            }
        }
    }

    private fun set(id: String, change: (ScheduledText) -> ScheduledText) = keep(list.value.map { if (it.id == id) change(it) else it })

    /** Null: accepted, or not known yet. */
    private suspend fun send(text: ScheduledText): Problem? {
        if (!sending.add(text.id)) return null
        try {
            val sms = SendSms.newBuilder().setAddress(text.address).setBody(text.text).setSubscriptionId(text.subscription).setClientMessageId(text.id)
            val reply = link.request(Envelope.newBuilder().setScheduleSms(ScheduleSms.newBuilder().setSms(sms).setSendAtMs(maxOf(0, text.sendAtMs))))
            if (!reply.hasScheduledList()) return Problem.NEEDS_UPDATE
            apply(reply.scheduledList, whole = false)
            return null
        } catch (e: LinkFailure) {
            return if (e.mayHaveHappened) null else problem(e)
        } finally {
            sending -= text.id
        }
    }

    private fun problem(e: LinkFailure): Problem = if (e.kind != LinkFailure.Kind.REMOTE) Problem.NOT_CONNECTED else when (e.code) {
        ProtoError.Code.BUSY -> Problem.TOO_MANY
        ProtoError.Code.PERMISSION_DENIED -> Problem.NOT_ALLOWED
        ProtoError.Code.UNSUPPORTED -> Problem.NEEDS_UPDATE
        ProtoError.Code.NOT_FOUND -> Problem.GONE
        else -> Problem.INVALID
    }

    /** A push: whole. */
    fun receive(list: ScheduledList, session: Long) {
        if (session < this.session) return
        this.session = session
        apply(list, whole = true)
    }

    private fun apply(theirs: ScheduledList, whole: Boolean) {
        inexact.value = theirs.inexact
        for (message in theirs.messagesList.take(500)) {
            val id = message.clientMessageId
            val known = list.value.any { it.id == id }
            when (message.state) {
                ScheduledSms.State.WAITING ->
                    if (known) set(id) { it.copy(state = ScheduledText.State.WAITING, sendAtMs = message.sendAtMs) }
                    else if (id.isNotEmpty()) keep(
                        list.value + ScheduledText(
                            id, messages.open(message.address), message.address, message.body, message.subscriptionId, message.sendAtMs, ScheduledText.State.WAITING,
                        ),
                    )
                ScheduledSms.State.HANDED_OVER -> becomeMessage(id)
                ScheduledSms.State.CANCELLED -> if (known) keep(list.value.filter { it.id != id })
                ScheduledSms.State.MISSED -> if (known) set(id) { it.copy(state = ScheduledText.State.MISSED) }
                ScheduledSms.State.FAILED -> if (known) set(id) { it.copy(state = ScheduledText.State.FAILED) }
                else -> Unit
            }
        }
        if (!whole) return
        val there = theirs.messagesList.map { it.clientMessageId }.toSet()
        keep(
            list.value.map { if (it.state == ScheduledText.State.WAITING && it.id !in there) it.copy(state = ScheduledText.State.LOST) else it }
                .filterNot { it.state.isOver && now() - it.sendAtMs > REMEMBERED_MS },
        )
    }

    /** It is a message of the conversation from here on; SmsStatus tells the rest. Also when that comes first. */
    fun becomeMessage(id: String) {
        val text = list.value.firstOrNull { it.id == id } ?: return
        messages.addScheduled(id, text.thread, text.text, text.subscription, text.sendAtMs, now())
        keep(list.value.filter { it.id != id })
    }

    fun reset() {
        list.value = emptyList()
    }

    private companion object {
        const val KEY = "scheduledTexts"

        /** The phone forgets what is over after this. */
        const val REMEMBERED_MS = 7 * 24 * 3600_000L
    }
}
