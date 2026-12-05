package dev.simbridge.link

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.block.BlockDesk
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.call.RejectText
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.several.ElsewhereDesk
import dev.simbridge.link.sharing.SharingDesk
import dev.simbridge.link.sms.HistoryPager
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.sms.SmsStore
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.EnvelopeRouter
import dev.simbridge.protocol.link.LinkListener
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallSnapshot
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SimList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * What the phone does for authenticated iPhones: SMS, calls, SIM list, device status, call log, contacts,
 * internet sharing and what [RequestDesk]s are for. Free of Android types.
 *
 * Everything runs on [executor], which must have a single thread and also deliver the LinkServer's events (see [EventSplit]).
 */
internal class LinkHub(
    private val executor: ScheduledExecutorService,
    store: SmsStore,
    private val incoming: IncomingSms,
    private val outgoing: OutgoingSms,
    private val sims: SimSource,
    private val status: DeviceStatusSource,
    private val calls: CallCenter,
    private val observer: Observer = object : Observer {},
    /** Null: call log and contacts are answered with UNSUPPORTED. */
    private val sync: PhoneSync? = null,
    /** Null: internet sharing is answered with UNSUPPORTED. */
    private val sharing: SharingDesk? = null,
    /** Whatever has no desk is answered with UNSUPPORTED. */
    private val desks: List<RequestDesk> = emptyList(),
    /** Null: RejectCall knows no texts. */
    rejectText: RejectText? = null,
    /** Null: nobody is blocked. */
    private val blocks: BlockDesk? = null,
    /** Null: ElsewhereRequest is answered with UNSUPPORTED (several.md). */
    private val elsewhere: ElsewhereDesk? = null,
) : LinkListener {
    /** For the app's screen. Called on the executor; calls without a change are possible. */
    interface Observer {
        /** The open control sessions, by [peerTag]. */
        fun onSessions(byPeer: Map<String, Set<TransportKind>>) {}
        fun onConnectionEnded(kind: TransportKind, reason: CloseReason) {}

        /** Before the iPhones are told. */
        fun onCall(state: CallState) {}

        /** A call that a connected iPhone may take the sound of. */
        fun onSoundExpected() {}
    }

    private val sessions = LinkedHashSet<ControlSession>()
    private val active = HashMap<String, ControlSession>()
    private val pager = HistoryPager(store)

    // What each peer's active session was told last, so that a change and its reversal both reach it.
    private val lastSims = HashMap<String, SimList>()
    private val lastStatus = HashMap<String, DeviceStatus>()

    private val router = EnvelopeRouter(
        buildMap<Envelope.PayloadCase, (LinkRequest) -> Unit> {
            put(Envelope.PayloadCase.SEND_SMS, outgoing::handle)
            put(Envelope.PayloadCase.SMS_HISTORY_REQUEST, ::history)
            put(Envelope.PayloadCase.ANSWER_CALL, calls::answer)
            put(Envelope.PayloadCase.REJECT_CALL, if (rejectText != null) rejectText::onReject else { request -> calls.reject(request) })
            put(Envelope.PayloadCase.END_CALL, calls::end)
            put(Envelope.PayloadCase.PLACE_CALL, calls::place)
            put(Envelope.PayloadCase.SET_MUTED, calls::setMuted)
            put(Envelope.PayloadCase.SEND_DTMF, calls::sendDtmf)
            put(Envelope.PayloadCase.MOVE_CALL, calls::move)
            put(Envelope.PayloadCase.HOLD_CALL, calls::hold)
            if (sync != null) {
                put(Envelope.PayloadCase.CALL_LOG_SYNC_REQUEST, sync::onCallLogRequest)
                put(Envelope.PayloadCase.CONTACTS_SYNC_REQUEST, sync::onContactsRequest)
                put(Envelope.PayloadCase.SAVE_CONTACT, sync::onSaveContact)
                put(Envelope.PayloadCase.MMS_SYNC_REQUEST, sync::onMmsRequest)
                for (kind in listOf(Envelope.PayloadCase.EDIT_CONTACT, Envelope.PayloadCase.STAR_CONTACT)) put(kind, sync::onEditContact)
                for (kind in ROWS) put(kind, sync::onRowRequest)
            }
            // Read on one device: the others are told, whatever this phone may do with it.
            if (elsewhere != null) {
                put(Envelope.PayloadCase.MARK_THREAD_READ) { request ->
                    elsewhere.read(peerTag(request.session.peerStaticKey), request.envelope.markThreadRead)
                    if (sync != null) sync.onRowRequest(request) else request.error(ProtoError.Code.UNSUPPORTED)
                }
            }
            if (sharing != null) put(Envelope.PayloadCase.SHARING_REQUEST, sharing::onRequest)
            for (desk in desks) desk.kinds.forEach { put(it, desk::onRequest) }
            if (elsewhere != null) put(elsewhere.kind, elsewhere::onRequest)
        },
    )

    private val allDesks: List<RequestDesk> = desks + listOfNotNull(elsewhere)

    init {
        calls.onChanged = ::sendCallState
        if (elsewhere != null) outgoing.onStored = elsewhere::sent
        calls.onEmergency = { blocks?.onEmergency() }
    }

    // ------------------------------------------------------------ LinkListener, already on the executor

    override fun onPaired(peerStaticKey: ByteArray) {
        sync?.onPaired(peerStaticKey)
        allDesks.forEach { it.onPaired(peerStaticKey) }
        incoming.onPaired(peerStaticKey)
    }

    override fun onSessionOpened(session: ControlSession) {
        // Before anything else on this session, also when empty (calls.md).
        val told = calls.snapshot().callsList.filterNot { hides(session, it) }.map { owned(session, it) }
        session.send(Envelope.newBuilder().setCallSnapshot(CallSnapshot.newBuilder().addAllCalls(told)))
        sessions.add(session)
        notifySessions()
        if (told.any { !it.onPhone }) observer.onSoundExpected()
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) {
            active.remove(peer)
        } else {
            active[peer] = session
            // The whole state: changes may have been lost with the previous session.
            sendSims(peer, session, sims.current())
            sendStatus(peer, session, status.current())
        }
        sharing?.onActiveChanged(peerStaticKey, session)
        allDesks.forEach { it.onActiveChanged(peerStaticKey, session) }
        sync?.onActiveChanged(peerStaticKey, session)
        outgoing.onActiveChanged(peerStaticKey, session)
        incoming.onActiveChanged(peerStaticKey, session)
    }

    override fun onRequest(request: LinkRequest) = router.route(request)

    override fun onResponse(session: ControlSession, envelope: Envelope) {
        if (incoming.onResponse(session, envelope) || outgoing.onResponse(session, envelope) || desks.any { it.onResponse(session, envelope) }) return
        sync?.onResponse(session, envelope)
    }

    override fun onSessionClosed(session: ControlSession, reason: CloseReason) {
        sessions.remove(session)
        active.values.remove(session)
        sharing?.onClosed(session)
        allDesks.forEach { it.onClosed(session) }
        sync?.onClosed(session)
        incoming.onClosed(session)
        outgoing.onClosed(session)
        notifySessions()
    }

    override fun onConnectionClosed(kind: TransportKind, reason: CloseReason) = observer.onConnectionEnded(kind, reason)

    private fun notifySessions() {
        observer.onSessions(sessions.groupBy({ peerTag(it.peerStaticKey) }, { it.kind }).mapValues { it.value.toSet() })
    }

    private fun sendSims(peer: String, session: ControlSession, sims: SimList) {
        lastSims[peer] = sims
        session.send(Envelope.newBuilder().setSimList(sims))
    }

    private fun sendStatus(peer: String, session: ControlSession, status: DeviceStatus) {
        lastStatus[peer] = status
        session.send(Envelope.newBuilder().setDeviceStatus(status))
    }

    // ------------------------------------------------------------ events from the phone, any thread

    /** Unpaired on this phone, or by the iPhone. */
    override fun onUnpaired(peerStaticKey: ByteArray) {
        post { forget(peerStaticKey) }
    }

    private fun forget(peerStaticKey: ByteArray) {
        sync?.onUnpaired(peerStaticKey)
        allDesks.forEach { it.onUnpaired(peerStaticKey) }
        incoming.onUnpaired(peerStaticKey)
        outgoing.onUnpaired(peerStaticKey)
        val peer = peerTag(peerStaticKey)
        lastSims.remove(peer)
        lastStatus.remove(peer)
    }

    /** A call changed. Goes to every open session, because it must not wait for a connection that is dying. */
    private fun sendCallState(state: CallState) {
        observer.onCall(state)
        val told = sessions.filterNot { hides(it, state) }
        told.forEach { it.send(Envelope.newBuilder().setCallState(owned(it, state))) }
        if (state.sequence == 1L && !state.onPhone && told.isNotEmpty()) observer.onSoundExpected()
        if (state.state == CallState.State.ENDED) sync?.onCallEnded()
        val live = calls.snapshot().callsCount > 0
        desks.forEach { it.onCalls(live) }
    }

    private fun hides(session: ControlSession, state: CallState) = blocks?.hides(session.peerStaticKey, state) == true

    /** Each device hears whether the call is its own (several.md). */
    private fun owned(session: ControlSession, state: CallState): CallState {
        val owner = calls.ownerOf(state.callId)
        return state.toBuilder().setOwner(
            when (owner) {
                null -> CallState.Owner.OWNER_NONE
                peerTag(session.peerStaticKey) -> CallState.Owner.OWNER_YOU
                else -> CallState.Owner.OWNER_OTHER
            },
        ).build()
    }

    /** News for the calls of this phone, or a question about them. */
    fun onCalls(action: (CallCenter) -> Unit) = post { action(calls) }

    fun onCallLogChanged() = sync?.onCallLogChanged()

    fun onContactsChanged() = sync?.onContactsChanged()

    fun onMmsChanged() = sync?.onMmsChanged()

    fun onSharingChanged() = post { sharing?.onChanged() }

    /** Something happened that a desk wants to know. Runs on the hub's thread. */
    fun onDesk(action: () -> Unit) {
        post(action = action)
    }

    fun onInboxChanged() {
        post { incoming.sync() }
        sync?.onSmsChanged()
    }

    fun onAccessChanged() = sync?.onAccessChanged()

    /**
     * SMS_RECEIVED: the default messaging app stores the message about now, so look several times. [done] runs after
     * the last look.
     */
    fun onSmsBroadcast(done: () -> Unit) {
        SMS_LOOKS_MS.forEachIndexed { i, delay ->
            val last = i == SMS_LOOKS_MS.lastIndex
            val scheduled = post(delay) {
                try {
                    incoming.sync()
                } finally {
                    if (last) done()
                }
            }
            if (!scheduled && last) done()
        }
    }

    /** [done] runs after [ms]; the executor keeps the CPU awake until then. */
    fun stayAwake(ms: Long, done: () -> Unit) {
        if (!post(ms, done)) done()
    }

    fun onPartSent(token: Long, part: Int, errorCode: Int, messageId: Long?) = post { outgoing.onPartSent(token, part, errorCode, messageId) }

    fun onPartDelivered(token: Long, part: Int, delivered: Boolean) = post { outgoing.onPartDelivered(token, part, delivered) }

    /** SIMs, battery, signal or call audio may have changed. Sends only real changes. */
    fun onDeviceChanged() = post {
        if (active.isEmpty()) return@post
        val newSims = sims.current()
        val newStatus = status.current()
        for ((peer, session) in active.toList()) {
            if (newSims != lastSims[peer]) sendSims(peer, session, newSims)
            if (newStatus != lastStatus[peer]) sendStatus(peer, session, newStatus)
        }
    }

    private fun history(request: LinkRequest) {
        val page = try {
            pager.page(request.envelope.smsHistoryRequest)
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
            return
        }
        if (page == null) request.error(ProtoError.Code.INVALID_ARGUMENT)
        else request.reply(Envelope.newBuilder().setSmsHistoryPage(page))
    }

    private fun post(delayMs: Long = 0, action: () -> Unit): Boolean = try {
        executor.schedule(
            {
                try {
                    action()
                } catch (_: Exception) {
                    // May quote user data: not logged. The next event retries.
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
        true
    } catch (_: RejectedExecutionException) {
        false // shutting down
    }

    private companion object {
        val SMS_LOOKS_MS = longArrayOf(0, 300, 1_000, 2_500, 5_000)

        /** `rows.md`. */
        val ROWS = listOf(
            Envelope.PayloadCase.PHONE_ACCESS_REQUEST, Envelope.PayloadCase.ROWS_REQUEST, Envelope.PayloadCase.ROWS_CHECK, Envelope.PayloadCase.DELETE_ROWS,
            Envelope.PayloadCase.MARK_THREAD_READ,
        )
    }
}
