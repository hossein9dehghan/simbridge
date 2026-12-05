package dev.simbridge.ui.remote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MmsKind
import dev.simbridge.remote.sync.ScheduledText
import dev.simbridge.remote.text.Bidi
import dev.simbridge.remote.text.Script
import dev.simbridge.remote.text.TextLink
import dev.simbridge.remote.text.VerificationCode
import dev.simbridge.remote.view.ConversationItem
import dev.simbridge.remote.view.ConversationWindow
import dev.simbridge.remote.view.SimRule
import dev.simbridge.ui.components.CheckMark
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.components.numeral
import dev.simbridge.ui.screens.timeText
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where the user can go from a conversation. */
internal interface ConversationWays {
    fun back() = Unit
    fun person(address: String) = Unit
    fun add(number: String) = Unit
    fun forward(text: String) = Unit
    fun message(address: String) = Unit
    fun block(addresses: List<String>) = Unit
    fun delete(what: Deletion) = Unit
}

/** [onBack] null: the list stands beside it. [jump]: a message that was searched for. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationScreen(
    facts: RemoteFacts, state: ConversationWindow.State, actions: PhoneActions, ways: ConversationWays, showsBack: Boolean = true, jump: Long? = null, onOlder: () -> Unit = {},
    startChosen: Set<Long> = emptySet(), startLater: Boolean = false, startText: String? = null,
) {
    val c = state.conversation
    if (c == null) {
        RemotePage("", if (showsBack) ways::back else null) { Box(Modifier.padding(it)) }
        return
    }
    val scheduled = remember(facts.scheduled, c.id) { facts.scheduled.filter { it.thread == c.id } }
    val items = remember(state.messages, scheduled) { ConversationItem.of(state.messages, scheduled).asReversed() }
    var chosen by rememberSaveable(c.id, stateSaver = IdsSaver) { mutableStateOf(startChosen) }
    var touched by remember { mutableStateOf<TextLink?>(null) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val canReply = c.members.isEmpty() && Addresses.canReply(c.address)
    Follow(items, list, jump, state.loaded)
    val nearEnd by remember { derivedStateOf { list.layoutInfo.visibleItemsInfo.lastOrNull()?.let { it.index >= list.layoutInfo.totalItemsCount - 8 } ?: false } }
    LaunchedEffect(nearEnd, state.messages.size, state.loadingOlder, state.hasOlder) { if (nearEnd && state.hasOlder && state.loaded) { delay(300); onOlder() } }

    val marked = state.messages.filter { it.id in chosen }
    Scaffold(
        Modifier.imePadding(),
        topBar = {
            Column {
                if (marked.isEmpty()) ConversationBar(c, facts, actions, ways, showsBack, canReply) { chosen = setOfNotNull(state.messages.lastOrNull()?.id) }
                else MessagesBar(marked, actions, ways) { chosen = emptySet() }
                LocalLine.current()
            }
        },
        bottomBar = {
            when {
                marked.isNotEmpty() -> Spacer(Modifier.navigationBarsPadding())
                canReply -> Composer(facts, c, actions, startText, startLater) { scope.launch { list.scrollToItem(0) } }
                else -> Text(
                    stringResource(if (c.members.isNotEmpty()) R.string.r_group_read_only else R.string.r_cannot_reply),
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), Sim.colors.textSecondary, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        floatingActionButton = {
            val far by remember { derivedStateOf { list.firstVisibleItemIndex > 6 } }
            if (far) SmallFloatingActionButton({ scope.launch { list.animateScrollToItem(0) } }, containerColor = Sim.colors.surfaceMuted, contentColor = Sim.colors.text) {
                Icon(Glyphs.Down, stringResource(R.string.r_newest))
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { space ->
        if (state.loaded && items.isEmpty()) return@Scaffold FirstMessage(c, facts, Modifier.padding(space))
        LazyColumn(
            Modifier.fillMaxSize().padding(space), list, PaddingValues(horizontal = 12.dp, vertical = 8.dp), reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Bottom), horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(items, key = { it.key }, contentType = { it::class }) { item ->
                Box(Modifier.widthIn(max = COLUMN).fillMaxWidth()) {
                    when (item) {
                        is ConversationItem.Day -> DayHeader(item, facts)
                        is ConversationItem.Sim -> SimChange(item, facts)
                        is ConversationItem.Sender -> Text(nameText(facts.directory, item.address), Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                        is ConversationItem.Later -> LaterBubble(item.text, facts, actions)
                        is ConversationItem.Bubble -> MessageRow(
                            item, facts, actions, chosen = if (marked.isEmpty()) null else item.message.id in chosen, onLink = { touched = it }, onDelete = { ways.delete(Deletion.Messages(listOf(item.message.id))) },
                            onForward = { ways.forward(item.message.text) },
                        ) { chosen = if (item.message.id in chosen) chosen - item.message.id else chosen + item.message.id }
                    }
                }
            }
            if (state.hasOlder || state.loadingOlder) item(key = "older") {
                val label = stringResource(R.string.r_loading_older)
                Box(Modifier.fillMaxWidth().padding(16.dp).semantics { contentDescription = label }, Alignment.Center) {
                    if (Sim.still) Glyph(Glyphs.Refresh, Modifier.size(20.dp), Sim.colors.textTertiary) else if (state.loadingOlder) CircularProgressIndicator(Modifier.size(20.dp), Sim.colors.textTertiary, 2.dp)
                }
            }
        }
    }
    touched?.let { LinkSheet(it, facts, actions, ways) { touched = null } }
}

/** New ones are followed at the end, and what was searched for is shown once. */
@Composable
private fun Follow(items: List<ConversationItem>, list: LazyListState, jump: Long?, loaded: Boolean) {
    var jumped by rememberSaveable(jump) { mutableStateOf(false) }
    LaunchedEffect(loaded, jump, items.size) {
        if (!loaded || jumped || jump == null) return@LaunchedEffect
        val at = items.indexOfFirst { it is ConversationItem.Bubble && it.message.id == jump }
        if (at >= 0) {
            list.scrollToItem(at)
            jumped = true
        }
    }
    val newest = items.firstOrNull()?.key
    var before by remember { mutableStateOf(newest) }
    LaunchedEffect(newest) {
        if (newest != before && list.firstVisibleItemIndex <= 3) list.animateScrollToItem(0)
        before = newest
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationBar(c: Conversation, facts: RemoteFacts, actions: PhoneActions, ways: ConversationWays, showsBack: Boolean, canReply: Boolean, onSelect: () -> Unit) {
    val title = titleText(facts.directory, c)
    val blocked = c.address.isNotEmpty() && facts.blocks.rules.any { it.messages && it.matches(c.address) }
    TopAppBar(
        title = {
            val details = stringResource(R.string.r_details)
            Row(
                Modifier.clip(MaterialTheme.shapes.small)
                    .then(if (c.address.isNotEmpty()) Modifier.clickable(onClickLabel = details, role = Role.Button) { ways.person(c.address) } else Modifier)
                    .heightIn(min = 48.dp).semantics(mergeDescendants = true) { heading() }.padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(facts.directory, c, 36.dp)
                Spacer(Modifier.size(12.dp))
                Column {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    val slot = facts.slot(c.lastSubscription)
                    if (slot != null && !largeText) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SimBadge(slot)
                        Text(facts.info.sims.firstOrNull { it.subscription == c.lastSubscription }?.carrier.orEmpty(), color = Sim.colors.textSecondary, maxLines = 1, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        navigationIcon = { if (showsBack) BackIcon(ways::back) },
        actions = {
            if (canReply) BarButton(Glyphs.Call, stringResource(R.string.r_call)) { actions.call(c.address) }
            val ids = listOf(c.id)
            MoreMenu(
                items = listOfNotNull(
                    if (canReply && facts.directory.of(c.address) == null) MenuItem(stringResource(R.string.r_add_contact), Glyphs.Person) { ways.add(c.address) } else null,
                    MenuItem(stringResource(if (c.pinned) R.string.r_unpin else R.string.r_pin), RemoteGlyphs.Pin) { actions.pin(ids, !c.pinned) },
                    MenuItem(stringResource(if (c.muted) R.string.r_unmute else R.string.r_mute), if (c.muted) Glyphs.Bell else RemoteGlyphs.BellOff) { actions.mute(ids, !c.muted) },
                    if (c.address.isNotEmpty()) MenuItem(stringResource(R.string.r_notice_settings), Glyphs.Gear) { actions.openNoticeSettings(c) } else null,
                    MenuItem(stringResource(R.string.r_select_messages), Glyphs.Check, onClick = onSelect),
                    if (c.address.isEmpty()) null else if (blocked) MenuItem(stringResource(R.string.r_unblock), RemoteGlyphs.Block) { actions.block(listOf(c.address), false) }
                    else MenuItem(stringResource(R.string.r_block), RemoteGlyphs.Block, danger = true) { ways.block(listOf(c.address)) },
                    MenuItem(stringResource(R.string.r_delete_conversation), RemoteGlyphs.Trash, danger = true) { ways.delete(Deletion.Conversations(ids)) },
                ),
            )
        },
        colors = bar(MaterialTheme.colorScheme.background),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessagesBar(marked: List<Message>, actions: PhoneActions, ways: ConversationWays, onDone: () -> Unit) {
    BackHandler(onBack = onDone)
    val text = marked.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n\n")
    TopAppBar(
        title = { BarTitle(numeral(marked.size)) },
        navigationIcon = { BackIcon(onDone, close = true) },
        actions = {
            if (text.isNotEmpty()) {
                BarButton(RemoteGlyphs.Copy, stringResource(R.string.r_copy)) { actions.copy(text); onDone() }
                BarButton(RemoteGlyphs.Forward, stringResource(R.string.r_forward)) { ways.forward(text); onDone() }
            }
            BarButton(RemoteGlyphs.Trash, stringResource(R.string.r_delete)) { ways.delete(Deletion.Messages(marked.map { it.id })); onDone() }
        },
        colors = bar(Sim.colors.surfaceMuted),
    )
}

@Composable
private fun FirstMessage(c: Conversation, facts: RemoteFacts, modifier: Modifier) {
    val sim = SimRule.choose(facts.info, null, facts.sims, c.address, c.lastSubscription, facts.info.defaultSms)
    val carrier = facts.info.sims.firstOrNull { it.subscription == sim }?.carrier.orEmpty()
    Column(modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Avatar(facts.directory, c, 88.dp)
        Text(
            if (carrier.isEmpty()) stringResource(R.string.r_first_message) else stringResource(R.string.r_first_message_sim, carrier), Modifier.padding(top = 16.dp).widthIn(max = 320.dp),
            Sim.colors.textSecondary, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun DayHeader(day: ConversationItem.Day, facts: RemoteFacts) = Text(
    dayAndTime(day.dateMs, facts.now), Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp).semantics { heading() }, Sim.colors.textTertiary,
    textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium,
)

@Composable
private fun SimChange(change: ConversationItem.Sim, facts: RemoteFacts) {
    val slot = facts.slot(change.subscription) ?: return
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        SimBadge(slot, Sim.colors.textTertiary)
        Text(facts.info.sims.firstOrNull { it.subscription == change.subscription }?.carrier.orEmpty(), color = Sim.colors.textTertiary, style = MaterialTheme.typography.labelMedium)
    }
}

// ------------------------------------------------------------ messages

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageRow(
    item: ConversationItem.Bubble, facts: RemoteFacts, actions: PhoneActions, chosen: Boolean?, onLink: (TextLink) -> Unit, onDelete: () -> Unit, onForward: () -> Unit, onChoose: () -> Unit,
) {
    val m = item.message
    val out = m.outgoing
    // Pictures are not sent from here, so they are not sent again either.
    val canRetry = out && m.status == MessageStatus.FAILED && m.mms == null
    val words = messageWords(m)
    val code = remember(m.text, out) { if (out) null else VerificationCode.find(m.text) }
    val links = remember(words) { if (m.text.isEmpty()) emptyList() else TextLink.find(words) }
    val time = timeText(m.dateMs)
    val said = if (out) stringResource(R.string.r_you_said, words) else words
    val selectLabel = stringResource(R.string.r_select)
    val status = if (item.showsStatus) stringResource(statusText(m, canRetry)) else null
    var showsTime by remember { mutableStateOf(false) }
    val extra = listOfNotNull(
        if (m.text.isNotEmpty()) stringResource(R.string.r_copy) to { actions.copy(m.text) } else null,
        if (m.text.isNotEmpty()) stringResource(R.string.r_forward) to onForward else null,
        if (canRetry) stringResource(R.string.r_send_again) to { actions.retry(m.id) } else null,
        stringResource(R.string.r_delete) to onDelete,
    ) + links.map { stringResource(R.string.r_open_link, words.substring(it.start, it.end)) to { onLink(it) } }
    Row(
        Modifier.fillMaxWidth().padding(top = if (item.joins) 2.dp else 8.dp)
            .background(if (chosen == true) Sim.colors.surfaceMuted else Color.Transparent, MaterialTheme.shapes.medium)
            .combinedClickable(
                interactionSource = null, indication = null, onLongClickLabel = selectLabel, onLongClick = onChoose,
                onClickLabel = if (chosen != null) selectLabel else stringResource(if (canRetry) R.string.r_send_again else R.string.r_show_time),
            ) { if (chosen != null) onChoose() else if (canRetry) actions.retry(m.id) else showsTime = !showsTime }
            .semantics {
                contentDescription = said
                stateDescription = listOfNotNull(time, status).joinToString(", ")
                if (chosen != null) selected = chosen
                customActions = extra.map { (label, action) -> CustomAccessibilityAction(label) { action(); true } }
            }
            .alpha(if (m.id in facts.deleting.messages) 0.4f else 1f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (chosen != null) {
            Box(Modifier.padding(start = 4.dp, end = 8.dp)) { CheckMark(chosen, 24.dp) }
        }
        Column(Modifier.weight(1f), horizontalAlignment = if (out) Alignment.End else Alignment.Start) {
            m.mms?.let { Attachments(m, it, facts, actions, out, enabled = chosen == null) }
            if (words.isNotEmpty() || m.mms == null) {
                Box(
                    Modifier.padding(start = if (out) 48.dp else 0.dp, end = if (out) 0.dp else 48.dp).widthIn(max = 480.dp)
                        .background(if (out) Sim.colors.ink else if (chosen == true) Sim.colors.stroke else Sim.colors.surfaceMuted, bubbleShape(out, item.joins))
                        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                    Alignment.Center,
                ) { BubbleText(m, words, links, out, if (chosen == null) onLink else null) }
            }
            if (m.mms?.textCut == true && chosen == null) {
                FilledTonalButton({ actions.wholeText(m) }, Modifier.padding(top = 6.dp).heightIn(min = 48.dp)) { Text(stringResource(R.string.r_whole_text)) }
            }
            if (code != null && chosen == null) CodeButton(code, actions)
            if (status != null) Status(m, status)
            if (showsTime) Text(time, Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), Sim.colors.textTertiary, style = MaterialTheme.typography.labelMedium)
        }
    }
}

private fun bubbleShape(out: Boolean, joins: Boolean) =
    if (!joins) RoundedCornerShape(20.dp) else if (out) RoundedCornerShape(topStart = 20.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp) else RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 20.dp)

/** An MMS without a text says what it is, if its pictures do not. */
@Composable
private fun messageWords(m: Message): String {
    val mms = m.mms ?: return m.text
    return when {
        mms.notDownloaded -> stringResource(R.string.r_mms_not_downloaded_text)
        m.text.isNotEmpty() -> m.text
        mms.subject.isNotEmpty() -> ""
        mms.attachments.isEmpty() -> stringResource(RemoteWords.mms(MmsKind.EMPTY))
        else -> ""
    }.let { if (mms.subject.isEmpty()) it else if (it.isEmpty()) mms.subject else mms.subject + "\n" + it }
}

@Composable
private fun BubbleText(m: Message, words: String, links: List<TextLink>, out: Boolean, onLink: ((TextLink) -> Unit)?) {
    val color = if (out) Sim.colors.onInk else Sim.colors.text
    val text = remember(words, links, onLink == null) { linked(words, links, onLink) }
    val italic = m.mms?.notDownloaded == true
    // In its own direction, and on the side where its language begins.
    val direction = when (Script.of(words)) {
        Script.PERSIAN -> LayoutDirection.Rtl
        Script.LATIN -> LayoutDirection.Ltr
        null -> LocalLayoutDirection.current
    }
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Text(text, Modifier.clearAndSetSemantics {}, color, fontStyle = if (italic) FontStyle.Italic else null, style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content))
    }
}

private fun linked(text: String, links: List<TextLink>, onLink: ((TextLink) -> Unit)?): AnnotatedString = buildAnnotatedString {
    var rest = 0
    for (link in links) {
        if (link.end > text.length) break
        append(text, rest, link.start)
        // In Persian text the groups of a number would stand in the wrong order.
        val shown = text.substring(link.start, link.end).let { if (link.kind == TextLink.Kind.NUMBER) Bidi.ltr(it) else it }
        if (onLink == null) append(shown) else {
            withLink(LinkAnnotation.Clickable(link.target, TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))) { onLink(link) }) { append(shown) }
        }
        rest = link.end
    }
    append(text, rest, text.length)
}

private fun statusText(m: Message, canRetry: Boolean): Int = when {
    m.status == MessageStatus.SENDING -> R.string.r_sending
    m.status == MessageStatus.SENT -> R.string.r_sent
    m.status == MessageStatus.DELIVERED -> R.string.r_delivered
    !canRetry -> R.string.r_not_sent_by_phone
    m.unconfirmed -> R.string.r_not_confirmed_retry
    else -> R.string.r_not_sent_retry
}

@Composable
private fun Status(m: Message, text: String) {
    val failed = m.status == MessageStatus.FAILED
    Row(Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp).clearAndSetSemantics {}, verticalAlignment = Alignment.CenterVertically) {
        if (failed) {
            Glyph(RemoteGlyphs.Error, Modifier.size(16.dp), Sim.colors.danger)
            Spacer(Modifier.size(6.dp))
        }
        Text(text, color = if (failed) Sim.colors.danger else Sim.colors.textTertiary, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun CodeButton(code: String, actions: PhoneActions) {
    var copied by remember { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) {
        delay(2_000)
        copied = false
    }
    FilledTonalButton({ actions.copy(code, code = true); copied = true }, Modifier.padding(top = 6.dp).heightIn(min = 48.dp)) {
        Icon(if (copied) Glyphs.Check else RemoteGlyphs.Copy, null, Modifier.size(18.dp))
        Spacer(Modifier.size(8.dp))
        Text(if (copied) stringResource(R.string.r_copied) else stringResource(R.string.r_copy_code_number, numberText(code)))
    }
}

/** A text that the SIM phone sends at its time. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LaterBubble(text: ScheduledText, facts: RemoteFacts, actions: PhoneActions) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.End) {
        Box(
            Modifier.padding(start = 48.dp).widthIn(max = 480.dp).clip(RoundedCornerShape(20.dp)).background(Sim.colors.inkSoft)
                .combinedClickable(onClickLabel = stringResource(R.string.r_more)) { menu = true }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Text(text.text, color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content))
            Menu(menu, { menu = false }, laterItems(text, actions))
        }
        Row(Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Glyph(if (text.state.isOver) RemoteGlyphs.Error else Glyphs.Clock, Modifier.size(16.dp), if (text.state.isOver) Sim.colors.danger else Sim.colors.textTertiary)
            Text(laterState(text, facts), color = if (text.state.isOver) Sim.colors.danger else Sim.colors.textTertiary, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun laterItems(text: ScheduledText, actions: PhoneActions): List<MenuItem> = if (text.state.isOver) listOf(
    MenuItem(stringResource(R.string.r_later_edit), RemoteGlyphs.Write) { actions.cancelScheduled(text, edit = true) },
    MenuItem(stringResource(R.string.r_later_remove), RemoteGlyphs.Trash, danger = true) { actions.cancelScheduled(text) },
) else listOf(
    MenuItem(stringResource(R.string.r_later_edit), RemoteGlyphs.Write) { actions.cancelScheduled(text, edit = true) },
    MenuItem(stringResource(R.string.r_later_cancel), RemoteGlyphs.Trash, danger = true) { actions.cancelScheduled(text) },
)

@Composable
internal fun laterState(text: ScheduledText, facts: RemoteFacts): String = when (text.state) {
    ScheduledText.State.UNCONFIRMED -> stringResource(R.string.r_later_unconfirmed)
    ScheduledText.State.WAITING -> stringResource(if (facts.inexact) R.string.r_later_about else R.string.r_later_at, laterText(text.sendAtMs, facts.now))
    ScheduledText.State.MISSED -> stringResource(R.string.r_later_missed)
    ScheduledText.State.FAILED -> stringResource(R.string.r_later_failed)
    ScheduledText.State.LOST -> stringResource(R.string.r_later_lost)
}

/** What can be done with something in a text. Nothing is done before one of these is touched. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinkSheet(link: TextLink, facts: RemoteFacts, actions: PhoneActions, ways: ConversationWays, onDismiss: () -> Unit) = ModalBottomSheet(onDismiss, containerColor = Sim.colors.surface) {
    Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
        Text(
            if (link.kind == TextLink.Kind.NUMBER) nameText(facts.directory, link.target) else Bidi.ltr(link.target),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleMedium,
        )
        when (link.kind) {
            TextLink.Kind.NUMBER -> {
                ActionRow(stringResource(R.string.r_call), Glyphs.Call) { onDismiss(); actions.call(link.target) }
                ActionRow(stringResource(R.string.r_message), Glyphs.Message) { onDismiss(); ways.message(link.target) }
                if (facts.directory.of(link.target) == null) ActionRow(stringResource(R.string.r_add_contact), Glyphs.Person) { onDismiss(); ways.add(link.target) }
            }
            TextLink.Kind.WEB -> ActionRow(stringResource(R.string.r_open_web), Glyphs.Globe, detail = stringResource(R.string.r_open_web_text)) { onDismiss(); actions.open(link) }
            TextLink.Kind.MAIL -> ActionRow(stringResource(R.string.r_open_mail), RemoteGlyphs.Mail) { onDismiss(); actions.open(link) }
        }
        ActionRow(stringResource(R.string.r_copy), RemoteGlyphs.Copy) { onDismiss(); actions.copy(link.target) }
    }
}
