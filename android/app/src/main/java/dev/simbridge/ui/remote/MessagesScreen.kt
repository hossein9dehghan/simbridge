package dev.simbridge.ui.remote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.text.Bidi
import dev.simbridge.remote.view.Found
import dev.simbridge.ui.components.CheckMark
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.components.numeral
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.delay

/** Every conversation. [selected]: the one that stands beside it on a wide screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessagesScreen(facts: RemoteFacts, actions: PhoneActions, selected: Long? = null, open: (Long, Long?) -> Unit, onNew: () -> Unit, onDelete: (Deletion) -> Unit, onBlock: (List<String>) -> Unit, startQuery: String? = null, startChosen: Set<Long> = emptySet()) {
    var query by rememberSaveable { mutableStateOf(startQuery) }
    var chosen by rememberSaveable(stateSaver = IdsSaver) { mutableStateOf(startChosen) }
    var found by remember { mutableStateOf<List<Found>>(emptyList()) }
    LaunchedEffect(query, facts.conversations) {
        val text = query.orEmpty()
        if (text.isBlank()) found = emptyList() else {
            if (startQuery == null) delay(200)
            found = actions.search(text)
        }
    }
    val marked = facts.conversations.filter { it.id in chosen }
    Scaffold(
        topBar = {
            Column {
                when {
                    marked.isNotEmpty() -> ChosenBar(marked, facts, actions, onDelete, onBlock) { chosen = emptySet() }
                    query != null -> SearchBar(query.orEmpty(), { query = it }, { query = null }, focus = startQuery == null)
                    else -> TopAppBar(
                        title = { BarTitle(stringResource(R.string.r_messages)) },
                        actions = { if (facts.conversations.isNotEmpty()) BarButton(RemoteGlyphs.Search, stringResource(R.string.r_search)) { query = "" } },
                        colors = bar(MaterialTheme.colorScheme.background),
                    )
                }
                LocalLine.current()
            }
        },
        floatingActionButton = {
            if (marked.isEmpty() && query == null) FloatingActionButton(onNew, containerColor = Sim.colors.ink, contentColor = Sim.colors.onInk) { Icon(RemoteGlyphs.Write, stringResource(R.string.r_new_message)) }
        },
    ) { space ->
        when {
            !facts.loaded -> Column(Modifier.padding(space)) { repeat(5) { LoadingRow() } }
            query != null -> Results(query.orEmpty(), found, facts, space, open)
            facts.conversations.isEmpty() -> EmptyState(Glyphs.Message, stringResource(R.string.r_no_messages), stringResource(R.string.r_no_messages_text), Modifier.padding(space))
            else -> LazyColumn(Modifier.fillMaxSize().padding(space), contentPadding = PaddingValues(bottom = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                items(facts.conversations, key = { it.id }) { c ->
                    SwipeRow(c, facts, actions, enabled = marked.isEmpty(), onDelete = { onDelete(Deletion.Conversations(listOf(c.id))) }, modifier = Modifier.animateItem().widthIn(max = COLUMN)) {
                        ConversationRow(
                            c, facts, chosen = if (marked.isEmpty()) null else c.id in chosen, selected = c.id == selected,
                            accessibility = rowActions(c, actions, onDelete),
                            onClick = { if (marked.isEmpty()) open(c.id, null) else chosen = if (c.id in chosen) chosen - c.id else chosen + c.id },
                            onLongClick = { chosen = chosen + c.id },
                        )
                    }
                }
            }
        }
    }
}

/** What a swipe does can be done without one. */
@Composable
private fun rowActions(c: Conversation, actions: PhoneActions, onDelete: (Deletion) -> Unit): List<CustomAccessibilityAction> = listOf(
    stringResource(if (c.unread > 0) R.string.r_mark_read else R.string.r_mark_unread) to { actions.setRead(listOf(c.id), c.unread > 0) },
    stringResource(if (c.pinned) R.string.r_unpin else R.string.r_pin) to { actions.pin(listOf(c.id), !c.pinned) },
    stringResource(if (c.muted) R.string.r_unmute else R.string.r_mute) to { actions.mute(listOf(c.id), !c.muted) },
    stringResource(R.string.r_delete) to { onDelete(Deletion.Conversations(listOf(c.id))) },
).map { (label, action) -> CustomAccessibilityAction(label) { action(); true } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChosenBar(marked: List<Conversation>, facts: RemoteFacts, actions: PhoneActions, onDelete: (Deletion) -> Unit, onBlock: (List<String>) -> Unit, onDone: () -> Unit) {
    val ids = marked.map { it.id }
    val unpinned = marked.any { !it.pinned }
    val loud = marked.any { !it.muted }
    val unread = marked.any { it.unread > 0 }
    BackHandler(onBack = onDone)
    TopAppBar(
        title = { BarTitle(numeral(marked.size)) },
        navigationIcon = { BackIcon(onDone, close = true) },
        actions = {
            BarButton(RemoteGlyphs.Pin, stringResource(if (unpinned) R.string.r_pin else R.string.r_unpin)) { actions.pin(ids, unpinned); onDone() }
            BarButton(if (loud) RemoteGlyphs.BellOff else Glyphs.Bell, stringResource(if (loud) R.string.r_mute else R.string.r_unmute)) { actions.mute(ids, loud); onDone() }
            BarButton(RemoteGlyphs.Trash, stringResource(R.string.r_delete)) { onDelete(Deletion.Conversations(ids)); onDone() }
            val addresses = marked.mapNotNull { it.address.takeIf(String::isNotEmpty) }
            MoreMenu(
                items = listOfNotNull(
                    MenuItem(stringResource(if (unread) R.string.r_mark_read else R.string.r_mark_unread), RemoteGlyphs.Unread) { actions.setRead(ids, unread); onDone() },
                    if (addresses.isEmpty()) null else MenuItem(stringResource(R.string.r_block), RemoteGlyphs.Block, danger = true) { onBlock(addresses); onDone() },
                ),
            )
        },
        colors = bar(Sim.colors.surfaceMuted),
    )
}

/** From the start: read or unread. From the end: delete, which is asked about. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(c: Conversation, facts: RemoteFacts, actions: PhoneActions, enabled: Boolean, onDelete: () -> Unit, modifier: Modifier, content: @Composable () -> Unit) {
    val now by rememberUpdatedState(c)
    val delete by rememberUpdatedState(onDelete)
    val state = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> actions.setRead(listOf(now.id), now.unread > 0)
                SwipeToDismissBoxValue.EndToStart -> delete()
                SwipeToDismissBoxValue.Settled -> Unit
            }
            // The row stays: what happens to it is seen when it has happened.
            false
        },
        positionalThreshold = { it * 0.4f },
    )
    SwipeToDismissBox(
        state, modifier = modifier, gesturesEnabled = enabled,
        backgroundContent = {
            val start = state.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            if (state.dismissDirection == SwipeToDismissBoxValue.Settled) return@SwipeToDismissBox
            Row(
                Modifier.fillMaxSize().background(if (start) Sim.colors.surfaceMuted else Sim.colors.dangerFill).padding(horizontal = 24.dp),
                if (start) Arrangement.Start else Arrangement.End, Alignment.CenterVertically,
            ) {
                val color = if (start) Sim.colors.text else Color.White
                Glyph(if (start) (if (c.unread > 0) Glyphs.Check else RemoteGlyphs.Unread) else RemoteGlyphs.Trash, Modifier.size(24.dp), color)
                Spacer(Modifier.size(10.dp))
                Text(stringResource(if (!start) R.string.r_delete else if (c.unread > 0) R.string.r_mark_read else R.string.r_mark_unread), color = color, style = MaterialTheme.typography.labelLarge)
            }
        },
    ) { Box(Modifier.background(MaterialTheme.colorScheme.background)) { content() } }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConversationRow(
    c: Conversation, facts: RemoteFacts, chosen: Boolean?, selected: Boolean = false, accessibility: List<CustomAccessibilityAction> = emptyList(),
    preview: AnnotatedString? = null, onClick: () -> Unit, onLongClick: (() -> Unit)? = null,
) {
    val unread = c.unread > 0
    val unreadWords = pluralStringResource(R.plurals.r_unread_count, c.unread, c.unread)
    val ground = when {
        chosen == true -> Sim.colors.surfaceMuted
        selected -> Sim.colors.inkSoft
        else -> Color.Transparent
    }
    Row(
        Modifier.fillMaxWidth().background(ground)
            .combinedClickable(onLongClickLabel = stringResource(R.string.r_select), onLongClick = onLongClick, onClick = onClick)
            .semantics(mergeDescendants = true) {
                if (chosen != null) this.selected = chosen
                if (accessibility.isNotEmpty()) customActions = accessibility
            }
            .alpha(if (c.id in facts.deleting.threads) 0.4f else 1f)
            .heightIn(min = 76.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (chosen == true) CheckMark(true, 48.dp) else Avatar(facts.directory, c)
        Spacer(Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            val date = listDate(c.lastDateMs, facts.now)
            val title = titleText(facts.directory, c)
            if (largeText) {
                Name(title, unread, 2)
                Text(date, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Name(title, unread, 1) }
                    Text(date, Modifier.padding(start = 12.dp), if (unread) Sim.colors.text else Sim.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (preview == null && c.lastOutgoing && c.lastStatus == MessageStatus.FAILED && c.id !in facts.drafts) {
                    Icon(RemoteGlyphs.Error, stringResource(R.string.r_not_sent), Modifier.padding(end = 6.dp).size(18.dp), Sim.colors.danger)
                }
                Text(
                    preview ?: previewText(c, facts), Modifier.weight(1f), if (unread) Sim.colors.text else Sim.colors.textSecondary,
                    maxLines = if (largeText) 3 else 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                )
                Row(Modifier.padding(start = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                    if (c.muted) Icon(RemoteGlyphs.BellOff, stringResource(R.string.r_muted), Modifier.size(16.dp), Sim.colors.textTertiary)
                    if (c.pinned) Icon(RemoteGlyphs.Pin, stringResource(R.string.r_pinned), Modifier.size(16.dp), Sim.colors.textTertiary)
                    SimBadge(facts.slot(c.lastSubscription), Sim.colors.textTertiary)
                    if (unread) Box(Modifier.background(Sim.colors.ink, CircleShape).heightIn(min = 20.dp).widthIn(min = 20.dp).padding(horizontal = 6.dp).semantics { contentDescription = unreadWords }, Alignment.Center) {
                        SmallNumber(numeral(c.unread), Sim.colors.onInk)
                    }
                }
            }
        }
    }
}

@Composable
private fun Name(text: String, bold: Boolean, lines: Int) =
    Text(text, color = Sim.colors.text, maxLines = lines, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, fontWeight = if (bold) FontWeight.SemiBold else null)

@Composable
private fun previewText(c: Conversation, facts: RemoteFacts): AnnotatedString {
    val draft = facts.drafts[c.id]
    // In its own direction, beside words in another.
    val last = Bidi.isolated(c.lastText.replace('\n', ' ').ifEmpty { c.lastMms?.let { stringResource(RemoteWords.mms(it)) }.orEmpty() })
    return buildAnnotatedString {
        when {
            draft != null -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = Sim.colors.text)) { append(stringResource(R.string.r_draft)) }
                append(' ')
                append(Bidi.isolated(draft.replace('\n', ' ')))
            }
            c.lastOutgoing -> append(stringResource(R.string.r_you_said, last))
            else -> append(last)
        }
    }
}

@Composable
private fun Results(query: String, found: List<Found>, facts: RemoteFacts, space: PaddingValues, open: (Long, Long?) -> Unit) {
    if (query.isNotBlank() && found.isEmpty()) return EmptyState(RemoteGlyphs.Search, stringResource(R.string.r_nothing_found), stringResource(R.string.r_nothing_found_text), Modifier.padding(space))
    LazyColumn(Modifier.fillMaxSize().padding(space)) {
        val (people, texts) = found.partition { it.message == null }
        if (people.isNotEmpty()) {
            item { RowHeading(stringResource(R.string.r_conversations)) }
            items(people, key = { "c${it.conversation.id}" }) { ConversationRow(it.conversation, facts, null, onClick = { open(it.conversation.id, null) }) }
        }
        if (texts.isNotEmpty()) {
            item { RowHeading(stringResource(R.string.r_messages)) }
            items(texts, key = { "m${it.conversation.id}" }) { f ->
                val message = f.message!!
                val shown = f.conversation.copy(lastDateMs = message.dateMs, lastOutgoing = message.outgoing, lastStatus = MessageStatus.SENT, unread = 0, pinned = false, muted = false, lastSubscription = message.subscription)
                ConversationRow(shown, facts, null, preview = AnnotatedString(Bidi.isolated(excerpt(message.text, query))), onClick = { open(f.conversation.id, message.id) })
            }
        }
        item { HorizontalDivider(color = Color.Transparent, thickness = 32.dp) }
    }
}

/** Where the words are, in a long text. */
internal fun excerpt(text: String, query: String): String {
    val at = text.indexOf(query.trim(), ignoreCase = true)
    val line = text.replace('\n', ' ')
    return if (at <= 40) line else "…" + line.substring(at - 30)
}

internal val IdsSaver = Saver<Set<Long>, LongArray>(save = { it.toLongArray() }, restore = { it.toSet() })
