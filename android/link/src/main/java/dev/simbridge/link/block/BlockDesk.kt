package dev.simbridge.link.block

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.BlockRequest
import dev.simbridge.protocol.v1.BlockState
import dev.simbridge.protocol.v1.BlockState.Screening
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.Envelope
import java.io.IOException
import dev.simbridge.protocol.v1.Error as ProtoError

/** Whom an iPhone does not want to hear (`blocking.md`). On the hub's thread. */
internal class BlockDesk(
    private val book: BlockBook,
    private val screening: () -> Screening,
    private val isEmergency: (String) -> Boolean,
    private val isWithheld: (callId: String) -> Boolean,
    private val wallMs: () -> Long,
    /** The list or the pause is another one. */
    private val changed: () -> Unit = {},
) : RequestDesk {
    private var content = book.read()
    private val active = HashMap<String, ControlSession>()
    private val asked = HashMap<ControlSession, BlockState>()

    /** What was decided for a call when an iPhone would first have been told of it. */
    private val hidden = LinkedHashMap<Pair<String, String>, Boolean>()

    override val kind = Envelope.PayloadCase.BLOCK_REQUEST

    override fun onRequest(request: LinkRequest) {
        val wish = request.envelope.blockRequest
        val peer = peerTag(request.session.peerStaticKey)
        when (wish.action) {
            BlockRequest.Action.GET -> Unit
            BlockRequest.Action.SET -> {
                if (wish.rulesCount > BlockRules.MAX_RULES || wish.rulesList.any { !BlockRules.valid(it, isEmergency) }) return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "rules") }
                if (wish.revision == stored(peer).revision) set(peer, wish)
            }
            else -> return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "action") }
        }
        val state = state(peer)
        request.reply(Envelope.newBuilder().setBlockState(state))
        asked[request.session] = state
    }

    private fun stored(peer: String): BlockState = content.lists[peer] ?: BlockState.getDefaultInstance()

    private fun set(peer: String, wish: BlockRequest) {
        val old = stored(peer)
        if (old.revision != 0L && old.rulesList == wish.rulesList && old.rejectOnPhone == wish.rejectOnPhone) return
        val fresh = BlockState.newBuilder().setRevision(old.revision + 1).addAllRules(wish.rulesList).setRejectOnPhone(wish.rejectOnPhone).build()
        change(content.lists + (peer to fresh), content.pausedUntilMs)
    }

    /** Throws when it cannot be stored: then nothing has changed. */
    private fun change(lists: Map<String, BlockState>, pausedUntilMs: Long) {
        val next = BlockBook.Content(lists, pausedUntilMs)
        book.write(next)
        content = next
        changed()
    }

    private fun state(peer: String): BlockState = stored(peer).toBuilder().setScreening(screening())
        .setPausedUntilMs(if (BlockBook.paused(content, wallMs())) content.pausedUntilMs else 0).build()

    /** How many rules there are and whether one wants this phone to reject, for the screen. */
    fun summary() = Summary(content.lists.values.sumOf { it.rulesCount }, content.lists.values.any { it.rejectOnPhone && it.rulesCount > 0 }, BlockBook.paused(content, wallMs()))

    class Summary(val rules: Int, val rejects: Boolean, val paused: Boolean)

    /** Whether the iPhone with [peerStaticKey] must not hear of [state]. Decided once for every call. */
    fun hides(peerStaticKey: ByteArray, state: CallState): Boolean {
        val peer = peerTag(peerStaticKey)
        val key = peer to state.callId
        hidden[key]?.let { return it }
        while (hidden.size >= MAX_DECIDED) hidden.remove(hidden.keys.first())
        return blocks(peer, state).also { hidden[key] = it }
    }

    private fun blocks(peer: String, state: CallState): Boolean {
        val rules = stored(peer).rulesList
        if (rules.isEmpty() || !state.incoming || state.onPhone || BlockBook.paused(content, wallMs())) return false
        if (state.address.isNotEmpty() && isEmergency(BlockRules.plain(state.address))) return false
        return BlockRules.blocksCall(rules, state.address, isWithheld(state.callId))
    }

    /** An emergency call on this phone. */
    fun onEmergency() {
        hidden.clear()
        try {
            change(content.lists, wallMs() + BlockRules.PAUSE_MS)
        } catch (_: IOException) {
            content = BlockBook.Content(content.lists, wallMs() + BlockRules.PAUSE_MS)
        }
        onChanged()
    }

    /** The screening role or the pause may be different. */
    fun onChanged() {
        for (session in active.values) {
            val known = asked[session] ?: continue
            val now = state(peerTag(session.peerStaticKey))
            if (now == known) continue
            asked[session] = now
            session.send(Envelope.newBuilder().setBlockState(now))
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
        hidden.keys.removeAll { it.first == peer }
        if (peer in content.lists) change(content.lists - peer, content.pausedUntilMs)
    }

    private companion object {
        const val MAX_DECIDED = 200
    }
}
