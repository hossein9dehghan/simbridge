package dev.simbridge.remote.view

import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessagePage
import dev.simbridge.remote.store.MessageStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** A conversation on the screen: its newest messages, and more of them as the user goes back. Ends with [scope]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationWindow(
    private val scope: CoroutineScope,
    private val store: MessageStore,
    private val thread: Long,
    /** Older messages from the phone; false: it has no more. */
    private val fetchOlder: suspend (Long) -> Boolean,
    /** A message that has to be in it from the beginning: found by a search. */
    private val wanted: Long? = null,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    data class State(
        val loaded: Boolean = false,
        /** Null: it is gone. */
        val conversation: Conversation? = null,
        /** The oldest first. */
        val messages: List<Message> = emptyList(),
        /** There may be older ones, here or on the phone. */
        val hasOlder: Boolean = false,
        val loadingOlder: Boolean = false,
    )

    private val states = MutableStateFlow(State())
    val state: StateFlow<State> get() = states
    private val limit = MutableStateFlow(PAGE)
    private var phoneHasMore = true

    init {
        scope.launch {
            if (wanted != null) withContext(io) { reach(wanted) }
            launch { store.watchConversation(thread).collect { c -> states.update { it.copy(conversation = c) } } }
            limit.flatMapLatest { store.watchLatest(thread, it) }.collect(::show)
        }
    }

    /** Large enough for a message that is far back. */
    private fun reach(message: Long) {
        while (limit.value < MOST) {
            val page = store.latest(thread, limit.value)
            if (!page.hasOlder || page.messages.any { it.id == message }) return
            limit.value *= 2
        }
    }

    private fun show(page: MessagePage) = states.update {
        it.copy(loaded = true, messages = page.messages, hasOlder = page.hasOlder || (phoneHasMore && it.conversation?.complete != true))
    }

    /** The user comes near the oldest. */
    fun older() {
        val now = states.value
        if (!now.loaded || now.loadingOlder || !now.hasOlder) return
        states.update { it.copy(loadingOlder = true) }
        scope.launch {
            try {
                val page = withContext(io) { store.latest(thread, limit.value) }
                if (!page.hasOlder && phoneHasMore && now.conversation?.let { !it.complete && it.phoneThread != 0L } == true) phoneHasMore = fetchOlder(thread)
                val more = withContext(io) { store.latest(thread, limit.value) }.hasOlder
                if (more) limit.value += PAGE
                states.update { it.copy(hasOlder = more || (phoneHasMore && it.conversation?.let { c -> !c.complete && c.phoneThread != 0L } == true)) }
            } finally {
                states.update { it.copy(loadingOlder = false) }
            }
        }
    }

    private companion object {
        const val PAGE = 40

        /** A bound for what a search may ask for. */
        const val MOST = 20_000
    }
}
