package dev.simbridge.ui.remote

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.text.DialIndex
import dev.simbridge.remote.text.DialProblem
import dev.simbridge.remote.text.TypedNumber
import dev.simbridge.remote.view.SimRule
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.FixedText
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.theme.Sim

internal val CALL_GREEN = Color(0xFF1C9A45)

/** The number that is typed, whom it may mean, and the SIM it is called from. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeypadScreen(facts: RemoteFacts, actions: PhoneActions, startNumber: String = "", onAdd: (String) -> Unit, onMessage: (String) -> Unit, startProblem: DialProblem.Kind? = null) {
    var number by rememberSaveable(startNumber) { mutableStateOf(startNumber) }
    var last by rememberSaveable { mutableStateOf("") }
    var chosenSim by rememberSaveable { mutableStateOf<Int?>(null) }
    var problem by remember { mutableStateOf(startProblem) }
    val index = remember(facts.directory) { DialIndex(facts.directory.contacts) }
    val matches = remember(index, number) { index.matches(number) }
    val sim = SimRule.choose(facts.info, chosenSim, facts.sims, number, 0, facts.info.defaultVoice)
    fun call() {
        if (number.isEmpty()) {
            // The number called last comes back.
            number = last.ifEmpty { facts.calls.firstOrNull { it.kind == CallKind.OUTGOING }?.let { TypedNumber.accepted(it.address) }.orEmpty() }
            return
        }
        when (val found = DialProblem.of(number, facts.region)) {
            null -> {
                last = number
                actions.call(number, sim)
                number = ""
            }
            DialProblem.Kind.SERVICE_CODE -> actions.runCode(number, sim)
            else -> problem = found
        }
    }
    Scaffold(
        topBar = {
            Column {
                TopAppBar(title = { BarTitle(stringResource(R.string.r_keypad)) }, colors = bar(MaterialTheme.colorScheme.background))
                LocalLine.current()
            }
        },
    ) { space ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(space), Alignment.Center) {
            val wide = maxWidth > maxHeight && maxHeight < 480.dp
            val key = minOf(84.dp, (if (wide) maxWidth / 2 else maxWidth - 48.dp) / 3 - 12.dp, (if (wide) maxHeight else maxHeight - 150.dp) / 5 - 8.dp).coerceAtLeast(50.dp)
            val pad: @Composable () -> Unit = { Pad(key, number, facts, sim, { number = (number + it).take(TypedNumber.LONGEST) }, { number = number.dropLast(1) }, { number = "" }, { number += "+" }, { chosenSim = it }, ::call) }
            val head: @Composable (Modifier) -> Unit = { m ->
                Column(m, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                    Matches(matches, number, facts, Modifier.weight(1f, fill = false), { number = TypedNumber.accepted(it) }, { actions.call(it, null) }, onAdd, onMessage)
                    Typed(number)
                }
            }
            if (wide) Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                head(Modifier.weight(1f))
                pad()
            } else Column(Modifier.fillMaxSize(), Arrangement.Bottom, Alignment.CenterHorizontally) {
                head(Modifier.weight(1f))
                pad()
            }
        }
    }
    problem?.let { kind ->
        Confirmation(
            stringResource(if (kind == DialProblem.Kind.EMERGENCY) R.string.r_emergency else R.string.r_not_a_number), stringResource(if (kind == DialProblem.Kind.EMERGENCY) R.string.r_emergency_text else R.string.r_not_a_number_text),
            stringResource(R.string.done), onConfirm = {}, onDismiss = { problem = null },
        )
    }
}

@Composable
private fun Typed(number: String) {
    val spoken = number.toList().joinToString(" ")
    val locale = appLocale
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 24.dp), Alignment.Center) {
        // As large as the line allows: it is read, and typed blind.
        FixedText(1.3f) {
            LeftToRight {
                Text(
                    RemoteWords.number(TypedNumber.grouped(number), locale), Modifier.clearAndSetSemantics { if (number.isNotEmpty()) { contentDescription = spoken; liveRegion = LiveRegionMode.Polite } }, Sim.colors.text,
                    fontSize = if (number.length > 16) 22.sp else if (number.length > 11) 28.sp else 36.sp, maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Clip, style = MaterialTheme.typography.headlineMedium,
                )
            }
        }
    }
}

/** Contacts that the digits may mean; or what can be done with a number that is nobody's. */
@Composable
private fun Matches(matches: List<DialIndex.Match>, number: String, facts: RemoteFacts, modifier: Modifier, onNumber: (String) -> Unit, onCall: (String) -> Unit, onAdd: (String) -> Unit, onMessage: (String) -> Unit) {
    LazyColumn(modifier.widthIn(max = COLUMN).fillMaxWidth(), reverseLayout = true) {
        if (matches.isEmpty() && Addresses.digits(number).length >= 3 && number.none { it in "*#" }) {
            item { ActionRow(stringResource(R.string.r_send_message), Glyphs.Message) { onMessage(number) } }
            item { ActionRow(stringResource(R.string.r_add_contact), Glyphs.Person) { onAdd(number) } }
        }
        items(matches, key = { it.contact.key + it.number.number }) { m ->
            PersonRow(m.contact, m.contact.name, labelText(m.number) + " · " + numberText(m.number.number), facts, trailing = {
                if (!m.complete) BarButton(Glyphs.Call, stringResource(R.string.r_call_name, m.contact.name)) { onCall(m.number.number) }
            }) { onNumber(m.number.number) }
        }
    }
}

private val KEYS = listOf("1" to "", "2" to "ABC", "3" to "DEF", "4" to "GHI", "5" to "JKL", "6" to "MNO", "7" to "PQRS", "8" to "TUV", "9" to "WXYZ", "*" to "", "0" to "+", "#" to "")

/** In the order that every phone has, whatever the language's direction is. */
@Composable
private fun Pad(
    key: Dp, number: String, facts: RemoteFacts, sim: Int, onKey: (String) -> Unit, onDelete: () -> Unit, onClear: () -> Unit, onPlus: () -> Unit, onSim: (Int) -> Unit, onCall: () -> Unit,
) = LeftToRight {
    Column(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        KEYS.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { row.forEach { (digit, letters) -> Key(key, digit, letters, { onKey(digit) }, if (digit == "0") onPlus else null) } }
        }
        Row(Modifier.width(key * 3 + 24.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Box(Modifier.size(key), Alignment.Center) { if (facts.showsSims) KeypadSim(facts, sim, onSim) }
            val call = stringResource(R.string.r_call)
            Box(Modifier.size(key).clip(CircleShape).background(CALL_GREEN).clickable(role = Role.Button, onClick = onCall).semantics { contentDescription = call }, Alignment.Center) {
                Glyph(Glyphs.Call, Modifier.size(key * 0.44f), Color.White)
            }
            Box(Modifier.size(key), Alignment.Center) { if (number.isNotEmpty()) DeleteKey(key, onDelete, onClear) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeleteKey(key: Dp, onDelete: () -> Unit, onClear: () -> Unit) {
    val label = stringResource(R.string.r_delete)
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier.size(key).clip(CircleShape).combinedClickable(role = Role.Button, onLongClickLabel = stringResource(R.string.r_clear), onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onClear() }, onClick = onDelete)
            .semantics { contentDescription = label },
        Alignment.Center,
    ) { Glyph(RemoteGlyphs.Backspace, Modifier.size(28.dp), Sim.colors.textSecondary) }
}

@Composable
private fun KeypadSim(facts: RemoteFacts, sim: Int, onSim: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.r_call_from)
    val name = simName(facts, sim)
    Column(
        Modifier.size(72.dp).clip(CircleShape).clickable(role = Role.DropdownList) { open = true }.semantics { contentDescription = label; stateDescription = name }, Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        FixedText(1.2f) {
            Column(Modifier.clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                SimBadge(facts.slot(sim), Sim.colors.text)
                Text(facts.info.sims.firstOrNull { it.subscription == sim }?.carrier.orEmpty(), Modifier.padding(top = 2.dp), Sim.colors.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        SimMenu(facts, sim, open, { open = false }, onSim)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Key(size: Dp, digit: String, letters: String, onClick: () -> Unit, onLong: (() -> Unit)?) {
    val haptics = LocalHapticFeedback.current
    val spoken = when (digit) {
        "*" -> stringResource(R.string.r_key_star)
        "#" -> stringResource(R.string.r_key_hash)
        else -> digit
    }
    Column(
        Modifier.size(size).clip(CircleShape).background(Sim.colors.surfaceMuted).combinedClickable(
            role = Role.Button, onLongClickLabel = if (onLong != null) stringResource(R.string.r_key_plus) else null,
            onLongClick = onLong?.let { { haptics.performHapticFeedback(HapticFeedbackType.LongPress); it() } },
        ) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }.semantics { contentDescription = spoken },
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        FixedText(1.15f) {
            Column(Modifier.clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                Text(RemoteWords.number(digit, appLocale), color = Sim.colors.text, fontSize = if (size < 64.dp) 22.sp else if (appLocale.language == "fa") 34.sp else 28.sp, lineHeight = 30.sp, style = MaterialTheme.typography.headlineMedium)
                if (letters.isNotEmpty() && size >= 60.dp) Text(letters, color = Sim.colors.textSecondary, fontSize = 10.sp, lineHeight = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp)
            }
        }
    }
}
