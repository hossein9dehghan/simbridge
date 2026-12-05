package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.MirrorChange
import dev.simbridge.protocol.v1.MirrorRequest
import dev.simbridge.protocol.v1.MirrorState
import dev.simbridge.protocol.v1.MirroredNotification
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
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

/**
 * What chosen apps of the SIM phone show there (notifications.md), as the iPhone's MirroredNotifications. Read only, off until the user switches it on here too, and kept in
 * memory only; the switch and the choices per app are kept (encrypted, with the pairing). Nothing here logs: not a text, not the name of an app. On [scope]'s single thread.
 */
class MirroredNotifications(private val scope: CoroutineScope, private val link: PhoneLink, private val db: PhoneDb) {
    /** What the phone says about its own side. */
    enum class PhoneState { UNKNOWN, OFF, NOT_ALLOWED, ON }

    /** The user's choice for one app, on this phone. */
    enum class AppChoice { NOTIFY, LIST_ONLY, OFF }

    data class Item(
        /** The phone's, opaque. */
        val key: String, val appId: String, val appName: String, val title: String, val text: String, val postedMs: Long,
        /** The phone left title and text out. */
        val hidden: Boolean,
    ) {
        companion object {
            fun of(n: MirroredNotification): Item? {
                if (n.key.isEmpty() || n.key.length > 200) return null
                return Item(
                    n.key, n.appId.take(200), n.appName.take(60), if (n.hidden) "" else n.title.take(120), if (n.hidden) "" else n.text.take(1000), n.postedMs, n.hidden,
                )
            }
        }
    }

    data class State(
        val enabled: Boolean = false,
        val phone: PhoneState = PhoneState.UNKNOWN,
        /** How many apps were chosen on the SIM phone. */
        val apps: Int = 0,
        /** Newest first, with those of apps that are off here. */
        val all: List<Item> = emptyList(),
        val choices: Map<String, AppChoice> = emptyMap(),
        val needsUpdate: Boolean = false,
    ) {
        /** Without those of apps that are off here. */
        val items get() = all.filter { choice(it.appName) != AppChoice.OFF }
        fun choice(app: String) = choices[app] ?: AppChoice.NOTIFY

        /** Names of apps, and what the user chose for them here. */
        val knownApps get() = (all.map { it.appName } + choices.keys).toSortedSet(String.CASE_INSENSITIVE_ORDER).toList()
    }

    /** What may be shown as a notification here: new, and of an app that notifies. The app decides the rest (not while it is looked at). */
    var onPosted: (Item) -> Unit = {}

    /** It is gone there, or here. */
    var onRemoved: (String) -> Unit = {}

    private val states = MutableStateFlow(load())
    val state: StateFlow<State> get() = states
    private var session = 0L

    /** By the phone's id of the app, for this session: PNG. */
    private val icons = HashMap<String, ByteArray>()
    private val loadingIcons = HashSet<String>()

    private fun load(): State {
        val enabled = db.value(ENABLED)?.let { it.isNotEmpty() && it[0] == 1.toByte() } ?: false
        val choices = db.value(CHOICES)?.let { unpack(it) { readMany { readText() to readText() } } }.orEmpty()
            .mapNotNull { (app, choice) -> AppChoice.entries.firstOrNull { it.name == choice }?.let { app to it } }.toMap()
        return State(enabled = enabled, choices = choices)
    }

    fun setChoice(app: String, choice: AppChoice) = scope.launch {
        val choices = if (choice == AppChoice.NOTIFY) states.value.choices - app else states.value.choices + (app to choice)
        update { copy(choices = choices) }
        if (choice != AppChoice.NOTIFY) states.value.all.filter { it.appName == app }.forEach { onRemoved(it.key) }
        db.setValue(CHOICES, pack {
            writeInt(choices.size)
            choices.forEach { (app, c) ->
                writeText(app)
                writeText(c.name)
            }
        })
    }

    fun setEnabled(enabled: Boolean) = scope.launch {
        if (enabled == states.value.enabled) return@launch
        db.setValue(ENABLED, byteArrayOf(if (enabled) 1 else 0))
        update { copy(enabled = enabled) }
        if (enabled) ask() else {
            forget()
            try {
                link.request(Envelope.newBuilder().setMirrorRequest(MirrorRequest.newBuilder().setStop(true)))
            } catch (_: LinkFailure) {
                // The next session does not ask.
            }
        }
    }

    fun connected() {
        icons.clear()
        loadingIcons.clear()
        if (states.value.enabled) scope.launch { ask() }
    }

    suspend fun ask() = scope.here {
        if (!states.value.enabled) return@here
        try {
            val reply = link.request(Envelope.newBuilder().setMirrorRequest(MirrorRequest.getDefaultInstance()))
            if (!reply.hasMirrorState() || !states.value.enabled) return@here
            update { copy(needsUpdate = false) }
            apply(reply.mirrorState, whole = true)
        } catch (e: LinkFailure) {
            if (e.isRemote(ProtoError.Code.UNSUPPORTED)) update { copy(needsUpdate = true) }
        }
    }

    fun receive(change: MirrorChange, session: Long) {
        if (!states.value.enabled || session < this.session) return
        this.session = session
        if (change.hasState()) apply(change.state, whole = false)
        var all = states.value.all
        for (key in change.removedList.take(500)) {
            all = all.filter { it.key != key }
            onRemoved(key)
        }
        val fresh = ArrayList<Item>()
        for (n in change.postedList.take(500)) {
            val item = Item.of(n) ?: continue
            val isNew = all.none { it.key == item.key && it.title == item.title && it.text == item.text }
            all = all.filter { it.key != item.key } + item
            if (isNew) fresh += item
        }
        update { copy(all = sorted(all)) }
        for (item in fresh) if (states.value.choice(item.appName) == AppChoice.NOTIFY && states.value.all.any { it.key == item.key }) onPosted(item)
    }

    private fun apply(m: MirrorState, whole: Boolean) {
        val phone = when (m.state) {
            MirrorState.State.OFF -> PhoneState.OFF
            MirrorState.State.NOT_ALLOWED -> PhoneState.NOT_ALLOWED
            MirrorState.State.ON -> PhoneState.ON
            else -> PhoneState.UNKNOWN
        }
        val before = states.value.all
        val all = when {
            whole -> m.notificationsList.mapNotNull(Item::of)
            phone != PhoneState.ON -> emptyList()
            else -> before
        }
        update { copy(phone = phone, apps = m.apps, all = sorted(all)) }
        // What is gone there is gone here.
        before.filter { old -> all.none { it.key == old.key } }.forEach { onRemoved(it.key) }
    }

    private fun sorted(items: List<Item>) = items.sortedByDescending { it.postedMs }.take(MOST)

    /** PNG of 64 px, kept for the session; null: not now. */
    suspend fun icon(appId: String): ByteArray? = scope.here {
        icons[appId]?.let { return@here it }
        if (appId.isEmpty() || !loadingIcons.add(appId)) return@here null
        try {
            val reply = link.request(Envelope.newBuilder().setFilePull(FilePull.newBuilder().setAppId(appId)))
            reply.fileChunk.data.toByteArray().takeIf { reply.hasFileChunk() && it.isNotEmpty() && it.size <= LARGEST_ICON }?.also { icons[appId] = it }
        } catch (_: LinkFailure) {
            null
        }
    }

    private fun forget() {
        states.value.all.forEach { onRemoved(it.key) }
        icons.clear()
        loadingIcons.clear()
        update { copy(all = emptyList(), phone = PhoneState.UNKNOWN) }
    }

    /** The pairing is over: everything goes with its database. */
    fun reset() = forget()

    private inline fun update(change: State.() -> State) {
        states.value = states.value.change()
    }

    companion object {
        const val MOST = 50
        private const val LARGEST_ICON = 8 shl 10
        private const val ENABLED = "mirrorOn"
        private const val CHOICES = "mirrorApps"
    }
}
