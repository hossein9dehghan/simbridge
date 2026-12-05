package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.EditContact
import dev.simbridge.protocol.v1.EmailAddress
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.protocol.v1.SaveContact
import dev.simbridge.protocol.v1.StarContact
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.ContactEmail
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readMany
import dev.simbridge.remote.store.readText
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/** A contact on its way to the SIM phone (sync.md, Saving a contact on Android). */
data class ContactDraft(
    /** Kept over every repeat: the phone saves each once. */
    val id: String = UUID.randomUUID().toString(),
    val wish: Wish,
    val state: State = State.WAITING,
) {
    sealed interface Wish {
        val key: String
    }

    data class New(val name: String, val numbers: List<ContactNumber>) : Wish {
        override val key get() = ""
    }

    data class AddNumbers(override val key: String, val numbers: List<ContactNumber>) : Wish

    /** How it should be, with everything; [version] of what the user changed. */
    data class Edit(override val key: String, val version: String, val name: String, val numbers: List<ContactNumber>, val emails: List<ContactEmail>) : Wish
    data class Star(override val key: String, val starred: Boolean) : Wish

    enum class State {
        /** Sent at the next connection, or again after a while. */
        WAITING,

        /** Contacts may not be changed on the phone. */
        NEEDS_PERMISSION,

        /** The SIM phone's app does not know it yet. */
        NEEDS_UPDATE,

        /** The phone does not take it as it is. */
        REFUSED,

        /** The contact is not there any more. */
        GONE,

        /** Changed on the phone meanwhile: the user decides. */
        CONFLICT,

        /** The phone has it; its copy is on the way here. */
        SAVED;

        val retriesByItself get() = this == WAITING || this == NEEDS_PERMISSION || this == NEEDS_UPDATE
    }
}

/**
 * Sends contacts to the SIM phone, one at a time, in the order of the user's wishes. Nothing is dropped without the phone's answer or the user's touch.
 * On [scope]'s single thread.
 */
class ContactOutbox(private val scope: CoroutineScope, private val link: PhoneLink, private val db: PhoneDb, private val timing: Timing = Timing()) {
    class Timing(
        /** The phone takes at most 20 in a minute. */
        val busyMs: Long = 65_000,
        val failedMs: Long = 30_000,
    )

    private val list = MutableStateFlow(emptyList<ContactDraft>())
    val drafts: StateFlow<List<ContactDraft>> get() = list

    /** Something else was changed there: it should be asked for. */
    var onConflict: () -> Unit = {}
    private var loaded = false
    private var task: Job? = null
    private var again: Job? = null
    private var sending: String? = null

    private fun load() {
        if (loaded) return
        loaded = true
        val saved = db.value(KEY)?.let { unpack(it) { readMany { readDraft() } } }.orEmpty().filter { it.state != ContactDraft.State.SAVED }
        list.value = saved + list.value
    }

    private fun save() = db.setValue(KEY, pack {
        writeInt(list.value.size)
        list.value.forEach { writeDraft(it) }
    })

    /** Limits of sync.md that the user should hear of at once. */
    fun isValid(wish: ContactDraft.Wish): Boolean {
        fun name(n: String) = n.trim().length in 1..200 && n.none(Char::isISOControl)
        fun numbers(l: List<ContactNumber>) = l.size in 1..20 && l.all { it.number.length in 1..64 && Addresses.digits(it.number).isNotEmpty() && it.number.none(Char::isISOControl) }
        return when (wish) {
            is ContactDraft.New -> name(wish.name) && numbers(wish.numbers)
            is ContactDraft.AddNumbers -> wish.key.isNotEmpty() && numbers(wish.numbers)
            is ContactDraft.Edit -> wish.version.isNotEmpty() && name(wish.name) && numbers(wish.numbers) && wish.emails.size <= 20 &&
                wish.emails.all { it.address.length in 3..200 && '@' in it.address && it.address.none(Char::isWhitespace) }
            is ContactDraft.Star -> wish.key.isNotEmpty()
        }
    }

    /** False: it is not valid, and nothing was kept. */
    suspend fun add(wish: ContactDraft.Wish): Boolean = scope.here {
        if (!isValid(wish)) return@here false
        load()
        // A later wish for the same takes the place of one that was not sent yet.
        val rest = if (wish is ContactDraft.Edit || wish is ContactDraft.Star) {
            list.value.filterNot { it.id != sending && it.wish::class == wish::class && it.wish.key == wish.key && it.state != ContactDraft.State.SAVED }
        } else {
            list.value
        }
        list.value = rest + ContactDraft(wish = wish)
        save()
        send()
        true
    }

    /** The user's touch. */
    suspend fun retry(id: String) = scope.here {
        set(id, ContactDraft.State.WAITING)
        send()
    }

    suspend fun discard(id: String) = scope.here {
        list.value = list.value.filter { it.id != id }
        save()
    }

    /** On every new session. */
    fun connected() {
        scope.launch {
            load()
            list.value = list.value.map { if (it.state.retriesByItself) it.copy(state = ContactDraft.State.WAITING) else it }
            send()
        }
    }

    /** The phone's copy came here. */
    fun arrived(directory: Directory) {
        val left = list.value.filterNot { it.state == ContactDraft.State.SAVED && isHere(it.wish, directory) }
        if (left.size == list.value.size) return
        list.value = left
        save()
    }

    private fun isHere(wish: ContactDraft.Wish, directory: Directory): Boolean = when (wish) {
        is ContactDraft.Star -> directory.contact(wish.key)?.starred == wish.starred
        is ContactDraft.Edit -> directory.contact(wish.key)?.let { it.version != wish.version } ?: true
        is ContactDraft.New -> wish.numbers.all { directory.of(it.number) != null }
        is ContactDraft.AddNumbers -> directory.contact(wish.key)?.let { c -> wish.numbers.all { n -> c.numbers.any { Addresses.same(it.number, n.number) } } } ?: true
    }

    fun reset() {
        again?.cancel()
        task?.cancel()
        list.value = emptyList()
        loaded = true
    }

    private fun set(id: String, state: ContactDraft.State) {
        list.value = list.value.map { if (it.id == id) it.copy(state = state) else it }
        save()
    }

    private fun send() {
        if (task?.isActive == true) return
        again?.cancel()
        task = scope.launch { sendAll() }
    }

    private suspend fun sendAll() {
        while (true) {
            val draft = list.value.firstOrNull { it.state == ContactDraft.State.WAITING } ?: return
            sending = draft.id
            var pause: Long? = null
            var offline = false
            val result = try {
                if (link.request(envelope(draft)).hasContactSaved()) ContactDraft.State.SAVED else ContactDraft.State.NEEDS_UPDATE
            } catch (e: LinkFailure) {
                when {
                    e.kind == LinkFailure.Kind.NOT_CONNECTED -> ContactDraft.State.WAITING.also { offline = true }
                    e.kind != LinkFailure.Kind.REMOTE -> ContactDraft.State.WAITING.also { pause = timing.failedMs }
                    else -> when (e.code) {
                        ProtoError.Code.PERMISSION_DENIED -> ContactDraft.State.NEEDS_PERMISSION
                        ProtoError.Code.UNSUPPORTED -> ContactDraft.State.NEEDS_UPDATE
                        ProtoError.Code.INVALID_ARGUMENT -> ContactDraft.State.REFUSED
                        ProtoError.Code.CONFLICT -> ContactDraft.State.CONFLICT
                        ProtoError.Code.NOT_FOUND -> ContactDraft.State.GONE
                        else -> ContactDraft.State.WAITING.also { pause = if (e.code == ProtoError.Code.BUSY) timing.busyMs else timing.failedMs }
                    }
                }
            } finally {
                sending = null
            }
            // Discarded meanwhile: the phone may have it all the same.
            set(draft.id, result)
            if (result == ContactDraft.State.CONFLICT) onConflict()
            if (result != ContactDraft.State.WAITING) continue
            val ms = pause
            if (!offline && ms != null) again = scope.launch {
                delay(ms)
                send()
            }
            return
        }
    }

    private fun envelope(draft: ContactDraft): Envelope.Builder {
        fun numbers(list: List<ContactNumber>) = list.map { PhoneNumber.newBuilder().setNumber(it.number).setLabel(it.label).setId(it.row).build() }
        val envelope = Envelope.newBuilder()
        return when (val wish = draft.wish) {
            is ContactDraft.Star -> envelope.setStarContact(StarContact.newBuilder().setLookupKey(wish.key).setStarred(wish.starred))
            is ContactDraft.Edit -> envelope.setEditContact(
                EditContact.newBuilder().setClientId(draft.id).setLookupKey(wish.key).setVersion(wish.version).setDisplayName(wish.name).addAllNumbers(numbers(wish.numbers))
                    .addAllEmails(wish.emails.map { EmailAddress.newBuilder().setAddress(it.address).setLabel(it.label).setId(it.row).build() }),
            )
            is ContactDraft.New -> envelope.setSaveContact(SaveContact.newBuilder().setClientId(draft.id).setDisplayName(wish.name).addAllNumbers(numbers(wish.numbers)))
            is ContactDraft.AddNumbers -> envelope.setSaveContact(SaveContact.newBuilder().setClientId(draft.id).setLookupKey(wish.key).addAllNumbers(numbers(wish.numbers)))
        }
    }

    private companion object {
        const val KEY = "contactDrafts"

        fun java.io.DataOutputStream.writeNumbers(list: List<ContactNumber>) {
            writeInt(list.size)
            list.forEach {
                writeText(it.number)
                writeText(it.normalized)
                writeText(it.label)
                writeLong(it.row)
                writeText(it.kind)
            }
        }

        fun java.io.DataInputStream.readNumbers() = readMany { ContactNumber(readText(), readText(), readText(), readLong(), readText()) }

        fun java.io.DataOutputStream.writeDraft(d: ContactDraft) {
            writeText(d.id)
            writeText(d.state.name)
            when (val wish = d.wish) {
                is ContactDraft.New -> {
                    writeByte(0)
                    writeText(wish.name)
                    writeNumbers(wish.numbers)
                }
                is ContactDraft.AddNumbers -> {
                    writeByte(1)
                    writeText(wish.key)
                    writeNumbers(wish.numbers)
                }
                is ContactDraft.Edit -> {
                    writeByte(2)
                    writeText(wish.key)
                    writeText(wish.version)
                    writeText(wish.name)
                    writeNumbers(wish.numbers)
                    writeInt(wish.emails.size)
                    wish.emails.forEach {
                        writeText(it.address)
                        writeText(it.label)
                        writeLong(it.row)
                        writeText(it.kind)
                    }
                }
                is ContactDraft.Star -> {
                    writeByte(3)
                    writeText(wish.key)
                    writeBoolean(wish.starred)
                }
            }
        }

        fun java.io.DataInputStream.readDraft(): ContactDraft {
            val id = readText()
            val state = ContactDraft.State.valueOf(readText())
            val wish = when (readByte().toInt()) {
                0 -> ContactDraft.New(readText(), readNumbers())
                1 -> ContactDraft.AddNumbers(readText(), readNumbers())
                2 -> ContactDraft.Edit(readText(), readText(), readText(), readNumbers(), readMany { ContactEmail(readText(), readText(), readLong(), readText()) })
                else -> ContactDraft.Star(readText(), readBoolean())
            }
            return ContactDraft(id, wish, state)
        }
    }
}
