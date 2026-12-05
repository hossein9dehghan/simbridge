package dev.simbridge.remote.sync

import dev.simbridge.protocol.link.ContactMatch
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readMany
import dev.simbridge.remote.store.readText
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which SIM the user wants for a person. Kept by the numbers, so that it survives a merge or another name, and by the phone's id of the SIM, so that a SIM
 * that is not in the phone any more counts for nothing.
 */
class SimChoices(private val db: PhoneDb) {
    private val states = MutableStateFlow(
        db.value(KEY)?.let { unpack(it) { readMany { readText() to readInt() } } }.orEmpty().toMap(),
    )
    val state: StateFlow<Map<String, Int>> get() = states

    /** Null: no wish. */
    fun subscription(address: String): Int? = of(states.value, address)

    /** [subscription] null: no wish any more. Blocking. */
    @Synchronized
    fun set(subscription: Int?, addresses: List<String>) {
        val keys = addresses.mapNotNull(::key)
        val new = if (subscription == null) states.value - keys.toSet() else states.value + keys.map { it to subscription }
        if (new == states.value) return
        db.setValue(KEY, pack {
            writeInt(new.size)
            new.forEach { (key, value) ->
                writeText(key)
                writeInt(value)
            }
        })
        states.value = new
    }

    companion object {
        private const val KEY = "simChoices"

        fun of(choices: Map<String, Int>, address: String): Int? = key(address)?.let(choices::get)

        /** The last 9 digits; short numbers as they are. Null for words and codes. */
        private fun key(address: String): String? {
            if (address.any { it.isLetter() || it in "*#" }) return null
            val digits = ContactMatch.asciiDigits(address).filter { it in '0'..'9' }
            return if (digits.isEmpty()) null else if (digits.length < 7) digits else digits.takeLast(9)
        }
    }
}

/** What was typed and not sent, by conversation. */
class Drafts(private val db: PhoneDb) {
    private val states = MutableStateFlow(
        db.value(KEY)?.let { unpack(it) { readMany { readLong() to readText() } } }.orEmpty().toMap(),
    )
    val state: StateFlow<Map<Long, String>> get() = states

    /** Blank: none. Blocking. */
    @Synchronized
    fun set(thread: Long, text: String) {
        val new = if (text.isBlank()) states.value - thread else states.value + (thread to text.take(LONGEST))
        if (new == states.value) return
        db.setValue(KEY, pack {
            writeInt(new.size)
            new.forEach { (id, draft) ->
                writeLong(id)
                writeText(draft)
            }
        })
        states.value = new
    }

    private companion object {
        const val KEY = "drafts"
        const val LONGEST = 10_000
    }
}
