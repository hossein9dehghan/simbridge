package dev.simbridge.link.mirror

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.files.Blob
import dev.simbridge.link.files.PullSource
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.MirrorChange
import dev.simbridge.protocol.v1.MirrorState
import dev.simbridge.protocol.v1.MirrorState.State
import dev.simbridge.protocol.v1.MirroredNotification
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Mirrored notifications for the iPhones (`notifications.md`): in memory only, and only of chosen apps. On the hub's thread. */
internal class MirrorDesk(
    private val choice: MirrorChoice,
    private val ownPackage: String,
    salt: ByteArray,
    private val clock: LinkClock,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    /** Small PNG of an app; blocking, any thread. */
    private val icon: (app: String) -> ByteArray?,
) : RequestDesk {
    private class Asked(val state: State, val apps: Int) {
        var toldState = state
        var toldApps = apps
        val posted = LinkedHashMap<String, MirroredNotification>()
        val removed = LinkedHashSet<String>()
        var sentMs = 0L
        var waiting = false
    }

    private val salt = salt.copyOf()

    /** What chosen apps show now, by our key, the newest last. */
    private val shown = LinkedHashMap<String, MirroredNotification>()

    /** Android's keys of them. */
    private val keys = HashMap<String, String>()
    private val packages = ConcurrentHashMap<String, String>()

    /** Apps of which an iPhone was sent something. Read by the files' thread. */
    private val known = ConcurrentHashMap<String, MutableSet<String>>()
    private val active = HashMap<String, ControlSession>()
    private val asked = HashMap<ControlSession, Asked>()
    private var connected = false

    override val kind = Envelope.PayloadCase.MIRROR_REQUEST

    override fun onRequest(request: LinkRequest) {
        if (request.envelope.mirrorRequest.stop) {
            asked.remove(request.session)
            request.reply(Envelope.newBuilder().setMirrorState(header()))
            return
        }
        asked.remove(request.session)
        val most = if (request.session.kind == TransportKind.GATT) GATT_BYTES else BYTES
        val state = header().toBuilder()
        var size = 100
        for (n in shown.values.reversed().sortedByDescending { it.postedMs }.take(MirrorRules.MAX_SHOWN)) {
            size += n.serializedSize + 6
            if (size > most) break
            state.addNotifications(n)
        }
        val peer = peerTag(request.session.peerStaticKey)
        state.notificationsList.forEach { know(peer, it) }
        asked[request.session] = Asked(state.state, state.apps)
        request.reply(Envelope.newBuilder().setMirrorState(state))
    }

    private fun know(peer: String, n: MirroredNotification) {
        known.getOrPut(peer) { ConcurrentHashMap.newKeySet() } += n.appId
    }

    private fun header(): MirrorState = MirrorState.newBuilder()
        .setState(if (!choice.on) State.OFF else if (connected) State.ON else State.NOT_ALLOWED).setApps(if (choice.on) choice.apps.size else 0).build()

    // ------------------------------------------------------------ from Android's listener

    /** Android gave us its notifications, or took them away (null). Also after the user's choice changed. */
    fun onAll(all: List<Seen>?) {
        connected = all != null
        val before = shown.toMap()
        shown.clear()
        keys.clear()
        all.orEmpty().sortedBy { it.postedMs }.forEach { seen -> message(seen)?.let { shown[it.key] = it } }
        shown.forEach { (key, n) -> if (before[key] != n) change { it.posted(key, n) } }
        (before.keys - shown.keys).forEach { key -> change { it.removed(key) } }
        tellAll()
    }

    fun onPosted(seen: Seen) {
        val n = message(seen)
        val key = keys[seen.key] ?: n?.key ?: return
        if (n == null) return onRemoved(seen.key) // it became something that is not for an iPhone
        shown.remove(key)
        shown[key] = n
        while (shown.size > 2 * MirrorRules.MAX_SHOWN) shown.remove(shown.keys.first())
        change { it.posted(key, n) }
        tellAll()
    }

    fun onRemoved(androidKey: String) {
        val key = keys.remove(androidKey) ?: return
        if (shown.remove(key) == null) return
        change { it.removed(key) }
        tellAll()
    }

    private fun message(seen: Seen): MirroredNotification? {
        val n = MirrorRules.show(seen, choice, ownPackage, key = { hash("k", it) }, appId = { hash("a", it) }) ?: return null
        keys[seen.key] = n.key
        packages[n.appId] = seen.app
        return n
    }

    private fun hash(kind: String, text: String) =
        base64Url(MessageDigest.getInstance("SHA-256").apply { update(salt); update(kind.toByteArray()); update(0) }.digest(text.toByteArray()).copyOf(12))

    // ------------------------------------------------------------ to the iPhones

    private fun Asked.posted(key: String, n: MirroredNotification) {
        removed.remove(key)
        posted.remove(key)
        posted[key] = n
    }

    private fun Asked.removed(key: String) {
        posted.remove(key)
        removed += key
    }

    private fun change(action: (Asked) -> Unit) = asked.values.forEach(action)

    private fun tellAll() = active.values.toList().forEach(::tell)

    private fun tell(session: ControlSession) {
        val mine = asked[session] ?: return
        val now = header()
        val stateChanged = now.state != mine.toldState || now.apps != mine.toldApps
        if (mine.waiting || (mine.posted.isEmpty() && mine.removed.isEmpty() && !stateChanged)) return
        val wait = mine.sentMs + GAP_MS - clock.nowMs()
        if (mine.sentMs != 0L && wait > 0) {
            mine.waiting = true
            later(wait) {
                mine.waiting = false
                if (asked[session] === mine && session in active.values) tell(session)
            }
            return
        }
        mine.sentMs = clock.nowMs()
        val change = MirrorChange.newBuilder().addAllRemoved(mine.removed)
        mine.removed.clear()
        if (stateChanged) {
            change.setState(now)
            mine.toldState = now.state
            mine.toldApps = now.apps
        }
        val peer = peerTag(session.peerStaticKey)
        var size = change.build().serializedSize
        while (mine.posted.isNotEmpty()) {
            val (key, n) = mine.posted.entries.last() // the newest; old ones fall off
            if (size + n.serializedSize > CHANGE_BYTES) break
            size += n.serializedSize + 6
            change.addPosted(0, n)
            know(peer, n)
            mine.posted.remove(key)
        }
        mine.posted.clear()
        session.send(Envelope.newBuilder().setMirrorChange(change))
    }

    /** For FilePull. */
    val icons = object : PullSource {
        override val gattLimit = MAX_ICON.toLong()

        override fun open(peer: String, pull: FilePull): Blob? {
            if (known[peer]?.contains(pull.appId) != true) return null
            val app = packages[pull.appId] ?: return null
            val png = icon(app)?.takeIf { it.size <= MAX_ICON } ?: return null
            return Blob(png.size.toLong()) { png }
        }
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    override fun onClosed(session: ControlSession) {
        asked.remove(session)
        active.values.remove(session)
    }

    override fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        active.remove(peer)
        known.remove(peer)
    }

    companion object {
        const val GAP_MS = 1_000L
        const val BYTES = 48 * 1024
        const val GATT_BYTES = 12 * 1024
        const val CHANGE_BYTES = 12 * 1024
        const val MAX_ICON = 8 * 1024
    }
}
