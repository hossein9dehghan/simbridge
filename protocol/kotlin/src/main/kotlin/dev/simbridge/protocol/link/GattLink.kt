package dev.simbridge.protocol.link

import dev.simbridge.protocol.crypto.Channel

/**
 * Responder side of one GATT central: fragments in both directions and notification flow control. Pure logic;
 * the Android GATT server feeds it and sends what it hands to [notify].
 *
 * When it is closed while the link is up, it first tells the central with a [RESET], in its turn, and then calls
 * [disconnect]; [ending] is called at once, because neither has to have an effect (`transport.md`).
 *
 * Input methods are called from one thread at a time; [send] may come from any thread.
 */
class GattLink private constructor(
    private val notify: (ByteArray) -> Boolean,
    private val disconnect: () -> Unit,
    private val ending: (GattLink) -> Unit,
    private val keepAwake: KeepAwake,
    private val maxQueuedBytes: Int,
) : LinkTransport {
    private class Outgoing(val bytes: ByteArray, val hold: KeepAwake.Hold, val onSent: () -> Unit)

    private val lock = Any()
    private val fragmenter = Fragmenter()
    private val messages = ArrayDeque<Outgoing>()

    /** Its fragments are being sent. */
    private var current: Outgoing? = null
    private var queuedBytes = 0
    private var fragments: Iterator<ByteArray> = emptyList<ByteArray>().iterator()
    private var awaitingSent = false
    private var limit = MIN_FRAGMENT_LIMIT
    private var notificationsEnabled = false
    private var closed = false

    /** The central is gone: nobody is left to be told. */
    private var down = false

    /** Closed, and [disconnect] was not called yet. */
    private var resetting = false
    private var resetSent = false
    private lateinit var connection: LinkConnection
    private val reassembler = Reassembler { connection.maxMessageSize }

    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** It was an authenticated session, not just an attempt. */
    val wasSession: Boolean get() = ::connection.isInitialized && connection.wasSession

    /** Closed, and its iPhone has a newer session over Bluetooth: it knows that this one is over. */
    val isSuperseded: Boolean get() = ::connection.isInitialized && connection.isSuperseded

    /** The ATT MTU changed. Applies from the next outgoing message on. */
    fun onMtu(mtu: Int) = synchronized(lock) { limit = (mtu - ATT_HEADER).coerceIn(MIN_FRAGMENT_LIMIT, MAX_FRAGMENT_LIMIT) }

    /** The central wrote the CCCD of TX. */
    fun onNotificationsEnabled(enabled: Boolean) {
        val lost = synchronized(lock) {
            val was = notificationsEnabled
            notificationsEnabled = enabled
            was && !enabled
        }
        // Without TX nothing can be answered, and an unfinished message could never be resumed.
        if (lost) connection.onTransportClosed()
    }

    /** One write to RX. False if the connection is (now) closed. */
    fun onWrite(value: ByteArray): Boolean {
        if (isClosed) return false
        if (!synchronized(lock) { notificationsEnabled }) {
            connection.onViolation()
            return false
        }
        val message = try {
            reassembler.add(value)
        } catch (_: LinkException) {
            connection.onViolation()
            return false
        }
        if (message != null) connection.onMessage(message)
        return !isClosed && !connection.isClosed // also while our Unpair is on its way
    }

    /** A rule outside the fragment stream was broken (prepared write, offset, wrong descriptor value). */
    fun onViolation() = connection.onViolation()

    /** `onNotificationSent` for this central. */
    fun onNotificationSent(success: Boolean) {
        var finished: Outgoing? = null
        val ok = synchronized(lock) {
            if (!awaitingSent) return
            awaitingSent = false
            if (closed) null
            else {
                if (success && !fragments.hasNext()) {
                    finished = current
                    current = null
                }
                success && pump()
            }
        }
        if (ok == null) return goOnEnding(success)
        connection.onProgress()
        finished?.let {
            it.onSent()
            it.hold.close()
        }
        if (!ok) connection.onTransportClosed()
    }

    /** The link is gone. */
    fun onDisconnected() {
        synchronized(lock) {
            down = true
            resetting = false
        }
        connection.onTransportClosed()
    }

    /** We end it, for example because the link is turned off. */
    fun end() = connection.close(CloseReason.LOCAL_CLOSE)

    override fun send(message: ByteArray): Boolean = send(message) {}

    override fun send(message: ByteArray, onSent: () -> Unit): Boolean {
        val hold = keepAwake.begin()
        val queued = synchronized(lock) {
            if (closed || !notificationsEnabled || (queuedBytes > 0 && queuedBytes + message.size > maxQueuedBytes)) {
                null
            } else {
                messages.addLast(Outgoing(message, hold, onSent))
                queuedBytes += message.size
                pump()
            }
        }
        if (queued == null) hold.close() // otherwise it ends when it was sent, or with the link
        return queued == true
    }

    override fun close() {
        val left: List<Outgoing>
        val up: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            left = listOfNotNull(current) + messages
            current = null
            messages.clear()
            queuedBytes = 0
            fragments = emptyList<ByteArray>().iterator()
            up = !down
            resetting = up
        }
        left.forEach { it.hold.close() }
        if (!up) return
        ending(this)
        goOnEnding(true)
    }

    /** Reset, then [disconnect]. Waits while a notification is on its way. */
    private fun goOnEnding(success: Boolean) {
        synchronized(lock) {
            if (!resetting || awaitingSent) return
            if (success && notificationsEnabled && !resetSent) {
                resetSent = true
                awaitingSent = true
                if (notify(RESET)) return // goes on in onNotificationSent
                awaitingSent = false
            }
            resetting = false
        }
        disconnect()
    }

    /** The stack did not confirm what it had to send: reset and [disconnect] anyway. */
    fun forceEnding() {
        synchronized(lock) {
            if (!resetting) return
            resetting = false
            if (notificationsEnabled && !resetSent) {
                resetSent = true
                notify(RESET)
            }
        }
        disconnect()
    }

    /** Sends the next fragment unless one is in flight. False if the notification could not be started. */
    private fun pump(): Boolean {
        if (awaitingSent || closed) return true
        if (!fragments.hasNext()) {
            val message = messages.removeFirstOrNull() ?: return true
            queuedBytes -= message.bytes.size
            current = message
            fragments = fragmenter.split(message.bytes, limit).iterator()
        }
        awaitingSent = true
        return notify(fragments.next()).also { if (!it) awaitingSent = false }
    }

    companion object {
        /** Opcode and handle of an ATT write or notification. */
        const val ATT_HEADER = 3
        const val MAX_QUEUED_BYTES = 2 * 1024 * 1024

        /** No fragment looks like this: it tells the central that its session is over, and an old one that we are broken. */
        private val RESET = byteArrayOf(0)

        /** Registers a central that started to use our service. Null (after [disconnect]) if it is refused. */
        fun open(
            server: LinkServer,
            notify: (ByteArray) -> Boolean,
            maxQueuedBytes: Int = MAX_QUEUED_BYTES,
            ending: (GattLink) -> Unit = {},
            disconnect: () -> Unit,
        ): GattLink? {
            val link = GattLink(notify, disconnect, ending, server.keepAwake, maxQueuedBytes)
            val connection = server.connect(TransportKind.GATT, link) ?: return null
            link.connection = connection
            connection.setChannel(Channel.CONTROL)
            return link
        }
    }
}
