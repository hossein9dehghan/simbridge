package dev.simbridge.ui.remote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.sync.Access
import dev.simbridge.remote.view.CallGroup
import dev.simbridge.remote.view.SimRule
import dev.simbridge.ui.components.CheckMark
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.components.numeral
import dev.simbridge.ui.screens.timeText
import dev.simbridge.ui.theme.Sim

internal interface CallWays {
    fun details(id: Long) = Unit
    fun person(address: String) = Unit
    fun message(address: String) = Unit
    fun add(number: String) = Unit
    fun block(addresses: List<String>) = Unit
    fun delete(what: Deletion) = Unit
    fun keypad() = Unit
}

internal fun callGlyph(kind: CallKind): ImageVector = when (kind) {
    CallKind.OUTGOING -> RemoteGlyphs.Out
    CallKind.MISSED -> RemoteGlyphs.Missed
    CallKind.REJECTED, CallKind.BLOCKED -> RemoteGlyphs.Rejected
    CallKind.INCOMING, CallKind.UNKNOWN -> RemoteGlyphs.In
}

/** The call log of the SIM phone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CallsScreen(facts: RemoteFacts, actions: PhoneActions, ways: CallWays, selected: Long? = null, startMissed: Boolean = false, startChosen: Set<Long> = emptySet(), startQuery: String? = null) {
    var missed by rememberSaveable { mutableStateOf(startMissed) }
    var query by rememberSaveable { mutableStateOf(startQuery) }
    var chosen by rememberSaveable(stateSaver = IdsSaver) { mutableStateOf(startChosen) }
    val groups = remember(facts.calls, facts.directory, missed, query) { CallGroup.of(CallGroup.filter(facts.calls, missed, query.orEmpty(), facts.directory)) }
    val marked = groups.filter { it.id in chosen }
    // Seen when it was looked at, and what comes meanwhile too.
    LaunchedEffect(facts.missed) { if (facts.missed > 0) actions.callsSeen() }
    DisposableEffect(Unit) { onDispose { actions.callsSeen() } }
    Scaffold(
        topBar = {
            Column {
                when {
                    marked.isNotEmpty() -> {
                        BackHandler { chosen = emptySet() }
                        TopAppBar(
                            title = { BarTitle(numeral(marked.size)) }, navigationIcon = { BackIcon({ chosen = emptySet() }, close = true) },
                            actions = { BarButton(RemoteGlyphs.Trash, stringResource(R.string.r_delete)) { ways.delete(Deletion.Calls(marked.flatMap { it.ids })); chosen = emptySet() } },
                            colors = bar(Sim.colors.surfaceMuted),
                        )
                    }
                    query != null -> SearchBar(query.orEmpty(), { query = it }, { query = null }, focus = startQuery == null)
                    else -> TopAppBar(
                        title = { BarTitle(stringResource(R.string.r_calls)) },
                        actions = {
                            if (facts.calls.isNotEmpty()) {
                                BarButton(RemoteGlyphs.Search, stringResource(R.string.r_search)) { query = "" }
                                MoreMenu(items = listOf(MenuItem(stringResource(R.string.r_delete_all_calls), RemoteGlyphs.Trash, danger = true) { ways.delete(Deletion.Calls(null)) }))
                            }
                        },
                        colors = bar(MaterialTheme.colorScheme.background),
                    )
                }
                LocalLine.current()
            }
        },
    ) { space ->
        when {
            !facts.loaded -> Column(Modifier.padding(space)) { repeat(5) { LoadingRow() } }
            facts.calls.isEmpty() -> EmptyState(
                Glyphs.Call, stringResource(R.string.r_no_calls), stringResource(if (facts.callAccess == Access.DENIED) R.string.r_calls_denied else R.string.r_no_calls_text), Modifier.padding(space),
                stringResource(R.string.r_open_keypad), ways::keypad,
            )
            else -> LazyColumn(Modifier.fillMaxSize().padding(space), contentPadding = PaddingValues(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                item(key = "filter") {
                    Row(Modifier.widthIn(max = COLUMN).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
                        for (only in listOf(false, true)) FilterChip(missed == only, { missed = only }, { Text(stringResource(if (only) R.string.r_missed else R.string.r_all)) }, Modifier.heightIn(min = 48.dp), shape = CircleShape)
                    }
                }
                if (groups.isEmpty()) item(key = "none") {
                    Text(
                        stringResource(if (query.isNullOrBlank()) R.string.r_no_missed else R.string.r_nothing_found), Modifier.fillMaxWidth().padding(32.dp), Sim.colors.textSecondary,
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                    )
                }
                items(groups, key = { it.id }) { group ->
                    CallGroupRow(
                        group, facts, actions, ways, chosen = if (marked.isEmpty()) null else group.id in chosen, selected = group.id == selected,
                        onClick = { if (marked.isEmpty()) ways.details(group.id) else chosen = if (group.id in chosen) chosen - group.id else chosen + group.id },
                        onLongClick = { chosen = chosen + group.id }, modifier = Modifier.animateItem().widthIn(max = COLUMN),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CallGroupRow(group: CallGroup, facts: RemoteFacts, actions: PhoneActions, ways: CallWays, chosen: Boolean?, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit, modifier: Modifier) {
    val call = group.newest
    val missed = call.kind == CallKind.MISSED
    val canCall = Addresses.canReply(call.address)
    val title = nameText(facts.directory, call.address)
    val extra = listOfNotNull(
        if (canCall) stringResource(R.string.r_message) to { ways.message(call.address) } else null,
        stringResource(R.string.r_delete) to { ways.delete(Deletion.Calls(group.ids)) },
    ).map { (label, action) -> CustomAccessibilityAction(label) { action(); true } }
    val ground = if (chosen == true) Sim.colors.surfaceMuted else if (selected) Sim.colors.inkSoft else Color.Transparent
    Row(
        modifier.fillMaxWidth().background(ground).combinedClickable(onLongClickLabel = stringResource(R.string.r_select), onLongClick = onLongClick, onClick = onClick)
            .semantics(mergeDescendants = true) {
                if (chosen != null) this.selected = chosen
                customActions = extra
            }
            .alpha(if (group.ids.any { it in facts.deleting.calls }) 0.4f else 1f)
            .heightIn(min = 72.dp).padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (chosen == true) CheckMark(true, 48.dp) else Avatar(facts.directory, call.address)
        Spacer(Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (group.calls.size > 1) stringResource(R.string.r_name_count, title, group.calls.size) else title, color = if (missed) Sim.colors.danger else Sim.colors.text, maxLines = if (largeText) 2 else 1,
                overflow = TextOverflow.Ellipsis, fontWeight = if (call.isNew) FontWeight.SemiBold else null, style = MaterialTheme.typography.bodyLarge,
            )
            Row(Modifier.padding(top = 2.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                CallIcon(call.kind)
                Text(stringResource(RemoteWords.call(call.kind)), Modifier.weight(1f, fill = false), Sim.colors.textSecondary, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
                SimBadge(facts.slot(call.subscription), Sim.colors.textTertiary)
                if (!largeText) Text("· " + listDate(call.dateMs, facts.now), color = Sim.colors.textSecondary, maxLines = 1, style = MaterialTheme.typography.bodyMedium)
            }
            if (largeText) Text(listDate(call.dateMs, facts.now), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        if (canCall && chosen == null) IconButton({ actions.call(call.address, SimRule.choose(facts.info, null, facts.sims, call.address, call.subscription, facts.info.defaultVoice)) }, Modifier.size(48.dp)) {
            Icon(Glyphs.Call, stringResource(R.string.r_call_name, title), tint = Sim.colors.text)
        }
    }
}

/** Never mirrored: the arrow points out or in. */
@Composable
private fun CallIcon(kind: CallKind) = LeftToRight { Glyph(callGlyph(kind), Modifier.size(16.dp), if (kind == CallKind.MISSED) Sim.colors.danger else Sim.colors.textSecondary) }

/** One row of the list: whom, what can be done, and each of its calls. */
@Composable
internal fun CallDetailScreen(id: Long, facts: RemoteFacts, actions: PhoneActions, ways: CallWays, onBack: (() -> Unit)?) {
    // Found again when a call was added to it.
    val group = remember(facts.calls, id) { CallGroup.of(facts.calls).firstOrNull { g -> g.ids.any { it == id } } }
    if (group == null) return RemotePage("", onBack) {}
    val address = group.newest.address
    val contact = facts.directory.of(address)
    val canCall = Addresses.canReply(address)
    RemotePage(
        stringResource(R.string.r_details), onBack,
        actions = { BarButton(RemoteGlyphs.Trash, stringResource(R.string.r_delete)) { ways.delete(Deletion.Calls(group.ids)); onBack?.invoke() } },
    ) { space ->
        LazyColumn(Modifier.fillMaxSize().padding(space), contentPadding = PaddingValues(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            item {
                Column(Modifier.widthIn(max = COLUMN).fillMaxWidth().padding(16.dp), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
                    Avatar(contact, address, 96.dp)
                    Text(nameText(facts.directory, address), Modifier.padding(top = 8.dp).semantics { heading() }, Sim.colors.text, textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineSmall)
                    if (contact != null) Text(numberText(address), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                }
                if (canCall) SideBySide(
                    Modifier.widthIn(max = COLUMN).padding(horizontal = 16.dp, vertical = 8.dp),
                    { m -> BigAction(Glyphs.Call, stringResource(R.string.r_call), m) { actions.call(address) } },
                    { m -> BigAction(Glyphs.Message, stringResource(R.string.r_message), m) { ways.message(address) } },
                    { m -> if (contact != null) BigAction(Glyphs.Person, stringResource(R.string.r_contact), m) { ways.person(address) } else BigAction(Glyphs.Plus, stringResource(R.string.r_add), m) { ways.add(address) } },
                )
            }
            item { RowHeading(stringResource(R.string.r_calls), Modifier.widthIn(max = COLUMN)) }
            items(group.calls, key = { it.id }) { OneCall(it, facts) }
            item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Sim.colors.stroke)
                Column(Modifier.widthIn(max = COLUMN)) {
                    if (address.isNotEmpty()) ActionRow(stringResource(R.string.r_copy_number), RemoteGlyphs.Copy) { actions.copy(address) }
                    val blocked = facts.blocks.rules.any { it.calls && it.matches(address) }
                    if (blocked) ActionRow(stringResource(R.string.r_unblock), RemoteGlyphs.Block) { actions.block(listOf(address), false) }
                    else ActionRow(stringResource(if (address.isEmpty()) R.string.r_block_withheld else R.string.r_block), RemoteGlyphs.Block, danger = true) { ways.block(listOf(address)) }
                }
            }
        }
    }
}

@Composable
private fun OneCall(call: CallRow, facts: RemoteFacts) = Row(
    Modifier.widthIn(max = COLUMN).fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.size(40.dp), Arrangement.Center, Alignment.CenterHorizontally) { CallIcon(call.kind) }
    Spacer(Modifier.size(16.dp))
    Column(Modifier.weight(1f)) {
        Text(stringResource(RemoteWords.call(call.kind)), color = if (call.kind == CallKind.MISSED) Sim.colors.danger else Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
        val length = if (call.durationS > 0) durationText(call.durationS) else null
        Text(listOfNotNull(stringResource(R.string.r_day_time, dayText(call.dateMs, facts.now), timeText(call.dateMs)), length).joinToString(" · "), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
    SimBadge(facts.slot(call.subscription), Sim.colors.textTertiary)
}
