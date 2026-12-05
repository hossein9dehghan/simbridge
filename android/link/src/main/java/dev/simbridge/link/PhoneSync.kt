package dev.simbridge.link

import dev.simbridge.link.calllog.CallLogSync
import dev.simbridge.link.contacts.ContactSaver
import dev.simbridge.link.contacts.ContactSync
import dev.simbridge.link.mms.MmsSync
import dev.simbridge.link.rows.RowDesk
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.RowKind
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * Call log and contacts, reading and saving, on a thread of their own: reading them can take long on an old phone, and a ringing call must
 * not wait for it. All methods return at once and may be called from any thread; their effects keep the order of the calls.
 */
internal class PhoneSync(
    /** Must have a single thread, the one that [callLog] and [contacts] use for "later". */
    private val executor: ScheduledExecutorService,
    private val callLog: CallLogSync,
    private val contacts: ContactSync,
    /** Null: new contacts are answered with UNSUPPORTED. */
    private val saver: ContactSaver? = null,
    /** Null: MMS are answered with UNSUPPORTED. */
    private val mms: MmsSync? = null,
    /** Null: reading and deleting on both phones is answered with UNSUPPORTED. */
    private val rows: RowDesk? = null,
) {
    private val waiting = AtomicInteger()

    fun onCallLogRequest(request: LinkRequest) = answer(request) { callLog.onRequest(request) }

    fun onContactsRequest(request: LinkRequest) = answer(request) { contacts.onRequest(request) }

    fun onSaveContact(request: LinkRequest) =
        if (saver == null) run { request.error(ProtoError.Code.UNSUPPORTED) } else answer(request) { saver.onRequest(request) }

    fun onMmsRequest(request: LinkRequest) =
        if (mms == null) run { request.error(ProtoError.Code.UNSUPPORTED) } else answer(request) { mms.onRequest(request) }

    /** EditContact and StarContact. */
    fun onEditContact(request: LinkRequest) =
        if (saver == null) run { request.error(ProtoError.Code.UNSUPPORTED) } else answer(request) { saver.onEdit(request) }

    /** Everything of `rows.md`. */
    fun onRowRequest(request: LinkRequest) =
        if (rows == null) run { request.error(ProtoError.Code.UNSUPPORTED) } else answer(request) { rows.onRequest(request) }

    private fun answer(request: LinkRequest, action: () -> Unit) {
        if (waiting.get() >= MAX_WAITING) {
            request.error(ProtoError.Code.BUSY)
            return
        }
        waiting.incrementAndGet()
        val queued = post {
            waiting.decrementAndGet()
            if (!request.session.isOpen) return@post
            try {
                action()
            } catch (_: Exception) {
                // The exception may quote user data; the iPhone and the log get only the fact.
                request.error(ProtoError.Code.INTERNAL)
            }
        }
        if (!queued) waiting.decrementAndGet()
    }

    fun onResponse(session: ControlSession, envelope: Envelope) {
        post { if (!callLog.onResponse(session, envelope) && mms?.onResponse(session, envelope) != true) contacts.onResponse(session, envelope) }
    }

    fun onPaired(peerStaticKey: ByteArray) {
        both({ callLog.onPaired(peerStaticKey) }, { contacts.onPaired(peerStaticKey) })
        post { mms?.onPaired(peerStaticKey) }
        post { saver?.forget(peerStaticKey) }
        post { rows?.forget(peerStaticKey) }
    }

    fun onUnpaired(peerStaticKey: ByteArray) {
        both({ callLog.onUnpaired(peerStaticKey) }, { contacts.onUnpaired(peerStaticKey) })
        post { mms?.onUnpaired(peerStaticKey) }
        post { saver?.forget(peerStaticKey) }
        post { rows?.forget(peerStaticKey) }
    }

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        both({ callLog.onActiveChanged(peerStaticKey, session) }, { contacts.onActiveChanged(peerStaticKey, session) })
        post { mms?.onActiveChanged(peerStaticKey, session) }
        post { rows?.onActiveChanged(peerStaticKey, session) }
    }

    fun onClosed(session: ControlSession) {
        both({ callLog.onClosed(session) }, { contacts.onClosed(session) })
        post { mms?.onClosed(session) }
        post { rows?.onClosed(session) }
    }

    fun onSmsChanged() {
        post { rows?.onChanged(RowKind.ROW_KIND_SMS) }
    }

    fun onMmsChanged() {
        post { mms?.onChanged() }
        post { rows?.onChanged(RowKind.ROW_KIND_MMS) }
    }

    /** What an iPhone may read and delete here may be another thing. */
    fun onAccessChanged() {
        post { rows?.onAccessChanged() }
    }

    fun onCallEnded() {
        post(action = callLog::onCallEnded)
    }

    fun onCallLogChanged() {
        post(action = callLog::onChanged)
        post { rows?.onChanged(RowKind.ROW_KIND_CALL) }
    }

    fun onContactsChanged() {
        post(action = contacts::onChanged)
    }

    /** One that fails does not keep the other from hearing it. */
    private fun both(first: () -> Unit, second: () -> Unit) {
        post(action = first)
        post(action = second)
    }

    private fun post(action: () -> Unit): Boolean = later(executor, 0, action)

    companion object {
        /** Requests that wait to be answered, of all iPhones together. */
        const val MAX_WAITING = 16

        /** Runs [action] on [executor]; its exceptions end only itself. False when shutting down. */
        fun later(executor: ScheduledExecutorService, delayMs: Long, action: () -> Unit): Boolean = try {
            executor.schedule(
                {
                    try {
                        action()
                    } catch (_: Exception) {
                        // May quote user data: not logged. The next change tries again.
                    }
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }
}
