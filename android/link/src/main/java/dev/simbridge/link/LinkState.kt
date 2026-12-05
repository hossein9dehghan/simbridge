package dev.simbridge.link

import dev.simbridge.link.files.FileTransfer
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.TransportKind

/** What the link is doing, for the screen. Holds no key, name of a person, phone number or message; of files their names. */
data class LinkState(
    val phase: Phase = Phase.OFF,
    val bluetooth: Bluetooth = Bluetooth.OFF,
    /** The TCP server listens. Says nothing about being in a Wi-Fi network. */
    val wifi: Boolean = false,
    /** The open control sessions by [dev.simbridge.link.store.PairedPhone.id]. */
    val connections: Map<String, Set<TransportKind>> = emptyMap(),
    /** The last connection that ended, authenticated or not. */
    val lastEnd: End? = null,
    /** Files between the phones, also those that just ended. */
    val files: List<FileTransfer> = emptyList(),
    val screening: Screening = Screening(),
    /** Scheduled messages that wait. */
    val scheduled: Int = 0,
) {
    enum class Phase { OFF, ON, FAILED }

    enum class Bluetooth {
        /** The link is off. */
        OFF,
        UNAVAILABLE,
        NO_PERMISSION,
        /** Bluetooth of the phone is off. */
        ADAPTER_OFF,
        STARTING,
        /** Advertising: an iPhone can find us. */
        READY,
        FAILED,
    }

    /** Whom iPhones do not want to hear: how many rules, whether this phone should reject them, and whether that is paused after an emergency call. */
    data class Screening(val rules: Int = 0, val rejects: Boolean = false, val paused: Boolean = false)

    data class End(val kind: TransportKind, val reason: CloseReason)
}

/** Holds the current [LinkState]; listeners are called through [dispatch] and always see the newest state. */
internal class LinkStates(private val dispatch: (() -> Unit) -> Unit) {
    private val listeners = LinkedHashSet<(LinkState) -> Unit>()

    @Volatile
    var current = LinkState()
        private set

    fun listen(listener: (LinkState) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun unlisten(listener: (LinkState) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    fun update(change: (LinkState) -> LinkState) {
        synchronized(this) {
            val next = change(current)
            if (next == current) return
            current = next
        }
        dispatch {
            val state = current
            synchronized(listeners) { listeners.toList() }.forEach { it(state) }
        }
    }
}
