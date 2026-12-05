package dev.simbridge.ui.remote

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.text.SmsLength
import dev.simbridge.remote.view.SimRule
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** The text, the SIM it goes out from, and Send; held, Send asks when. What was typed is kept as a draft. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Composer(facts: RemoteFacts, c: Conversation, actions: PhoneActions, startText: String?, startLater: Boolean, onSent: () -> Unit) {
    val kept = startText ?: facts.drafts[c.id].orEmpty()
    var field by rememberSaveable(c.id, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(kept, TextRange(kept.length))) }
    // Something came into the draft from elsewhere: a forwarded text, or a scheduled one that is changed.
    LaunchedEffect(kept) { if (field.text.isEmpty() && kept.isNotEmpty()) field = TextFieldValue(kept, TextRange(kept.length)) }
    LaunchedEffect(field.text) {
        delay(400)
        actions.draft(c.id, field.text)
    }
    val typed by rememberUpdatedState(field.text)
    DisposableEffect(c.id) { onDispose { actions.draft(c.id, typed) } }
    var chosenSim by rememberSaveable(c.id) { mutableStateOf<Int?>(null) }
    var later by remember { mutableStateOf(startLater) }
    val sim = SimRule.choose(facts.info, chosenSim, facts.sims, c.address, c.lastSubscription, facts.info.defaultSms)
    val text = field.text.trim()
    val tooLong = text.length > SmsLength.MAXIMUM
    val parts = SmsLength.parts(text)
    val can = text.isNotEmpty() && !tooLong
    fun clear() {
        field = TextFieldValue("")
        actions.draft(c.id, "")
        onSent()
    }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = COLUMN).fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(26.dp)).background(Sim.colors.surfaceMuted).heightIn(min = 52.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (facts.showsSims) SimChoice(facts, sim) { chosenSim = it; actions.chooseSim(listOf(c.address), it) }
                val hint = stringResource(R.string.r_text_message)
                Box(Modifier.weight(1f).padding(start = if (facts.showsSims) 0.dp else 18.dp, end = 12.dp), Alignment.CenterStart) {
                    BasicTextField(
                        field, { field = it }, Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { contentDescription = hint }, maxLines = 6,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Sim.colors.text, textDirection = TextDirection.Content),
                        cursorBrush = SolidColor(Sim.colors.text), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        decorationBox = { inner ->
                            Box(Modifier.padding(vertical = 8.dp), Alignment.CenterStart) {
                                if (field.text.isEmpty()) Text(hint, Modifier.clearAndSetSemantics {}, Sim.colors.textTertiary, maxLines = 1, style = MaterialTheme.typography.bodyLarge)
                                inner()
                            }
                        },
                    )
                }
                val count = when {
                    tooLong -> stringResource(R.string.r_too_long)
                    parts > 1 -> pluralStringResource(R.plurals.r_sms_parts, parts, parts)
                    else -> null
                }
                if (count != null) Text(count, Modifier.padding(end = 14.dp, bottom = 17.dp), if (tooLong) Sim.colors.danger else Sim.colors.textSecondary, style = MaterialTheme.typography.labelMedium)
            }
            val send = stringResource(R.string.r_send)
            Box(
                Modifier.padding(start = 6.dp, bottom = 1.dp).size(50.dp).clip(CircleShape).background(if (can) Sim.colors.ink else Sim.colors.surfaceMuted)
                    .combinedClickable(
                        enabled = can, role = Role.Button, onLongClickLabel = stringResource(R.string.r_later), onLongClick = if (facts.cannotSchedule) null else ({ later = true }),
                    ) {
                        actions.send(text, c.id, sim)
                        clear()
                    }.semantics { contentDescription = send },
                Alignment.Center,
            ) { Glyph(RemoteGlyphs.Send, Modifier.size(24.dp), if (can) Sim.colors.onInk else Sim.colors.textTertiary) }
        }
    }
    if (later && can) LaterSheet(facts, { later = false }) { at, done ->
        actions.schedule(text, c, sim, at) { problem ->
            if (problem == null) {
                later = false
                clear()
            }
            done(problem)
        }
    }
}

/** Which SIM, as the little card it is. */
@Composable
internal fun SimChoice(facts: RemoteFacts, sim: Int, onChoose: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.r_send_from)
    val name = simName(facts, sim)
    Box(Modifier.size(48.dp, 52.dp).clip(CircleShape).clickable(role = Role.DropdownList) { open = true }.semantics { contentDescription = label; stateDescription = name }, Alignment.Center) {
        Box(Modifier.clearAndSetSemantics {}) { SimBadge(facts.slot(sim), Sim.colors.text) }
        SimMenu(facts, sim, open, { open = false }, onChoose)
    }
}

@Composable
internal fun SimMenu(facts: RemoteFacts, sim: Int, open: Boolean, onDismiss: () -> Unit, onChoose: (Int) -> Unit) = DropdownMenu(open, onDismiss, containerColor = Sim.colors.surface) {
    facts.info.sims.forEach { card ->
        Row(
            Modifier.selectable(card.subscription == sim, role = Role.RadioButton) { onDismiss(); onChoose(card.subscription) }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(card.subscription == sim, null)
            Spacer(Modifier.size(12.dp))
            Text(simName(facts, card.subscription), color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
internal fun simName(facts: RemoteFacts, subscription: Int): String {
    val card = facts.info.sims.firstOrNull { it.subscription == subscription } ?: return stringResource(R.string.r_unknown)
    val slot = facts.info.slot(subscription)
    val name = card.carrier.ifEmpty { card.name }
    return if (slot == null) name else if (name.isEmpty()) stringResource(R.string.r_sim_number, slot) else stringResource(R.string.r_sim_number_name, slot, name)
}

/** When. Days in the calendar of the language. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LaterSheet(facts: RemoteFacts, onDismiss: () -> Unit, onChoose: (Long, (ScheduledTexts.Problem?) -> Unit) -> Unit) {
    var problem by remember { mutableStateOf<ScheduledTexts.Problem?>(null) }
    var picking by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismiss, containerColor = Sim.colors.surface) { LaterChoices(facts, problem, { at -> onChoose(at) { problem = it } }) { picking = true } }
    if (picking) LaterPicker(facts.now, { picking = false }) { at ->
        picking = false
        onChoose(at) { problem = it }
    }
}

@Composable
internal fun LaterChoices(facts: RemoteFacts, problem: ScheduledTexts.Problem?, onChoose: (Long) -> Unit, onPick: () -> Unit) {
    val choices = remember(facts.now / 60_000) { Later.choices(facts.now) }
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
        Text(stringResource(R.string.r_later), Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(if (problem != null) RemoteWords.schedule(problem) else if (facts.inexact) R.string.r_later_text_inexact else R.string.r_later_text), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
            if (problem != null) Sim.colors.danger else Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium,
        )
        choices.forEach { at -> ActionRow(laterText(at, facts.now), Glyphs.Clock) { onChoose(at) } }
        ActionRow(stringResource(R.string.r_later_pick), RemoteGlyphs.More, onClick = onPick)
    }
}

/** A day of the next year, and a time. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LaterPicker(now: Long, onDismiss: () -> Unit, onChoose: (Long) -> Unit) {
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    var day by rememberSaveable { mutableStateOf<Long?>(null) }
    val start = Instant.ofEpochMilli(now).atZone(zone).toLocalTime().plusHours(1)
    val time = rememberTimePickerState(start.hour, 0, android.text.format.DateFormat.is24HourFormat(LocalContext.current))
    val chosen = day
    val at = chosen?.let { Later.at(LocalDate.ofEpochDay(it), LocalTime.of(time.hour, time.minute), zone) }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Sim.colors.surface,
        title = { Text(stringResource(if (chosen == null) R.string.r_later_day else R.string.r_later_time), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge) },
        text = {
            if (chosen == null) LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(365) { i ->
                    val ms = Later.at(today.plusDays(i.toLong()), LocalTime.NOON, zone)
                    val words = when (i) {
                        0 -> stringResource(R.string.today)
                        1 -> stringResource(R.string.r_tomorrow)
                        else -> fullDay(ms)
                    }
                    Text(
                        words, Modifier.fillMaxWidth().clickable(role = Role.Button) { day = today.plusDays(i.toLong()).toEpochDay() }.heightIn(min = 48.dp).padding(vertical = 12.dp),
                        Sim.colors.text, style = MaterialTheme.typography.bodyLarge,
                    )
                }
            } else Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                TimePicker(
                    time, colors = TimePickerDefaults.colors(
                        clockDialColor = Sim.colors.surfaceMuted, selectorColor = Sim.colors.ink, clockDialSelectedContentColor = Sim.colors.onInk, timeSelectorSelectedContainerColor = Sim.colors.ink,
                        timeSelectorSelectedContentColor = Sim.colors.onInk, timeSelectorUnselectedContainerColor = Sim.colors.surfaceMuted, periodSelectorSelectedContainerColor = Sim.colors.surfaceMuted,
                        containerColor = Color.Transparent,
                    ),
                )
                if (at != null) Text(
                    if (at <= now) stringResource(R.string.r_later_past) else laterText(at, now), color = if (at <= now) Sim.colors.danger else Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = { if (at != null && at > now) PlainButton(stringResource(R.string.done)) { onChoose(at) } },
        dismissButton = { PlainButton(stringResource(if (chosen == null) R.string.cancel else R.string.back), color = Sim.colors.textSecondary) { if (chosen == null) onDismiss() else day = null } },
    )
}

/** Times that are often meant. */
internal object Later {
    fun at(day: LocalDate, time: LocalTime, zone: ZoneId): Long = day.atTime(time).atZone(zone).toInstant().toEpochMilli()

    /** In an hour, this evening, tomorrow morning, tomorrow evening: those that are far enough away. */
    fun choices(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<Long> {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = now.toLocalDate()
        val hour = now.plusMinutes(64).let { it.withMinute(it.minute / 5 * 5).withSecond(0).withNano(0) }.toInstant().toEpochMilli()
        val rest = listOf(at(today, LocalTime.of(20, 0), zone), at(today.plusDays(1), LocalTime.of(8, 0), zone), at(today.plusDays(1), LocalTime.of(20, 0), zone))
        return listOf(hour) + rest.filter { it - nowMs > 90 * 60_000 }
    }
}
