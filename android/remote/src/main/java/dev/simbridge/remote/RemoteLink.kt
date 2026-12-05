package dev.simbridge.remote

import dev.simbridge.protocol.link.KeepAwake
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.remote.audio.SoundWays
import dev.simbridge.remote.link.AudioConnection
import dev.simbridge.remote.link.AudioListener
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.LinkClient
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.link.LinkNote
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.pairing.SimPhone
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What the engines need of the connection. [RemoteLink] is the real one. */
interface PhoneLink {
    val state: StateFlow<RemoteState>

    /** The reply to [envelope]; an Error and everything else that went wrong is a [LinkFailure]. */
    suspend fun request(envelope: Envelope.Builder, timeoutMs: Long = 15_000): Envelope

    /** The same, but only while that session is the active one: for what has meaning on one session, or limits of its transport. */
    suspend fun requestOn(session: Long, envelope: Envelope.Builder, timeoutMs: Long = 15_000): Envelope

    /** On a session that is open, active or not: for files, which stay on Wi-Fi ([RemoteState.wifiSession]). */
    suspend fun requestOnOpen(session: Long, envelope: Envelope.Builder, timeoutMs: Long = 15_000): Envelope = requestOn(session, envelope, timeoutMs)
}

/** [LinkClient] for every thread. */
class RemoteLink(val loop: Loop, private val client: LinkClient, val awake: KeepAwake = KeepAwake.NONE) : PhoneLink {
    private val states = MutableStateFlow(RemoteState())
    override val state: StateFlow<RemoteState> get() = states
    private val paired = MutableStateFlow(client.phones)

    /** All paired phones; [RemoteState.phone] is the one that is used. */
    val phones: StateFlow<List<SimPhone>> get() = paired

    private val incoming = Channel<Incoming>(Channel.UNLIMITED)

    /** Control messages of the phone, in their order, buffered from the start. One collector. */
    val messages: Flow<Incoming> = incoming.receiveAsFlow()

    private val forgotten = Channel<Pair<SimPhone, Boolean>>(Channel.UNLIMITED)

    /** Phones that were unpaired, and whether they did it. One collector. */
    val unpaired: Flow<Pair<SimPhone, Boolean>> = forgotten.receiveAsFlow()

    /** Set before [begin]: for the history. Called on the loop. */
    var onNote: (LinkNote) -> Unit = {}

    /** Set before [begin]: calls must not wait for the store. On the loop; true: it was taken. */
    var onCall: (Incoming) -> Boolean = { false }

    /** Set before [begin]: on the loop, before [state] says it. */
    var onState: (RemoteState) -> Unit = {}

    /** The ways for the sound of calls. On the loop. */
    val ways: SoundWays get() = client

    /** The same as [request], on the loop and without a coroutine. */
    fun ask(envelope: Envelope.Builder, timeoutMs: Long, done: (Result<Envelope>) -> Unit) {
        client.request(envelope, timeoutMs, done = done)
    }

    /** Once. */
    fun begin() = loop.post {
        client.begin(object : LinkClient.Listener {
            override fun onState(state: RemoteState) {
                this@RemoteLink.onState(state)
                states.value = state
                paired.value = client.phones
            }

            override fun onMessage(message: Incoming) {
                val isCall = message.envelope.hasCallState() || message.envelope.hasCallSnapshot()
                if (!isCall || !onCall(message)) incoming.trySend(message)
            }

            override fun onNote(note: LinkNote) = this@RemoteLink.onNote(note)

            override fun onForgotten(phone: SimPhone, byPhone: Boolean) {
                paired.value = client.phones
                forgotten.trySend(phone to byPhone)
            }
        })
    }

    fun start() = loop.post { client.start() }
    fun stop() = loop.post { client.stop() }
    fun setForeground(on: Boolean) = loop.post { client.setForeground(on) }
    fun setCallActive(on: Boolean) = loop.post { client.setCallActive(on) }
    fun setMode(mode: ConnectionMode) = loop.post { client.setMode(mode) }
    fun retryNow() = loop.post { client.retryNow() }
    fun verify() = loop.post { client.verify() }
    fun permissionsChanged() = loop.post { client.permissionsChanged() }
    fun wokenByPhone() = loop.post { client.wokenByPhone() }
    fun hurry(on: Boolean) = loop.post { client.hurry(on) }
    fun use(phone: String) = loop.post { client.use(phone) }
    fun rename(phone: String, name: String) = loop.post { client.rename(phone, name) }

    /** Null: paired. Cancelling the coroutine cancels the pairing. */
    suspend fun pair(code: String, timeoutMs: Long = LinkClient.PAIRING_MS): PairingProblem? = suspendCancellableCoroutine { c ->
        c.invokeOnCancellation { loop.post { client.cancelPairing() } }
        loop.post { client.pair(code, timeoutMs) { if (c.isActive) c.resume(it) } }
    }

    fun cancelPairing() = loop.post { client.cancelPairing() }

    /** Returns when the phone was told, or there was nobody to tell. */
    suspend fun unpair(phone: String) = suspendCancellableCoroutine { c -> loop.post { client.unpair(phone) { if (c.isActive) c.resume(Unit) } } }

    override suspend fun request(envelope: Envelope.Builder, timeoutMs: Long): Envelope = ask(envelope, timeoutMs, null, false)

    override suspend fun requestOn(session: Long, envelope: Envelope.Builder, timeoutMs: Long): Envelope = ask(envelope, timeoutMs, session, false)

    override suspend fun requestOnOpen(session: Long, envelope: Envelope.Builder, timeoutMs: Long): Envelope = ask(envelope, timeoutMs, session, true)

    private suspend fun ask(envelope: Envelope.Builder, timeoutMs: Long, session: Long?, onOpen: Boolean): Envelope = suspendCancellableCoroutine { c ->
        loop.post {
            if (!c.isActive) return@post
            val takeBack = client.request(envelope, timeoutMs, session, onOpen) { result ->
                if (c.isActive) result.fold({ c.resume(it) }, { c.resumeWithException(it) })
            }
            c.invokeOnCancellation { loop.post(takeBack) }
        }
    }

    /** Sent without waiting for a reply. False: no session. */
    suspend fun send(envelope: Envelope.Builder): Boolean = suspendCancellableCoroutine { c -> loop.post { val sent = client.send(envelope); if (c.isActive) c.resume(sent) } }

    /** A sound connection beside the open session of [kind] (GATT: over L2CAP); null if it did not work. */
    suspend fun openAudio(kind: TransportKind, listener: AudioListener): AudioConnection? = suspendCancellableCoroutine { c ->
        loop.post { client.openAudio(kind, listener) { if (c.isActive) c.resume(it) else it?.close() } }
    }
}
