package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.HistoryDay
import dev.simbridge.ui.model.historyDays
import dev.simbridge.ui.model.historyLine
import dev.simbridge.ui.theme.Sim
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What happened to the connection, for a problem that nobody watched. It leaves this phone only by the user's hand. */
@Composable
internal fun HistoryScreen(history: Facts.History, actions: Actions, back: () -> Unit, nowMs: Long = System.currentTimeMillis()) {
    LaunchedEffect(Unit) { actions.readHistory() }
    Page(
        stringResource(R.string.history_title), back,
        bottom = if (history is Facts.History.Loaded && history.entries.isNotEmpty()) ({ PrimaryButton(stringResource(R.string.history_share), onClick = actions::shareHistory) }) else null,
    ) {
        Body(stringResource(R.string.history_text))
        Spacer(Modifier.height(16.dp))
        when (history) {
            Facts.History.Unread -> Group { LoadingRow() }
            Facts.History.Unreadable -> {
                Body(stringResource(R.string.history_unreadable), Modifier.padding(bottom = 16.dp), Sim.colors.text)
                SecondaryButton(stringResource(R.string.try_again), onClick = actions::readHistory)
            }
            is Facts.History.Loaded -> if (history.entries.isEmpty()) Empty() else Days(history.entries, nowMs)
        }
    }
}

@Composable
private fun Empty() = Group {
    Column(Modifier.fillMaxWidth().padding(20.dp).semantics(mergeDescendants = true) {}) {
        Text(stringResource(R.string.history_empty), Modifier.semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.history_empty_text), Modifier.padding(top = 4.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Days(entries: List<HistoryEntry>, nowMs: Long) {
    var shown by rememberSaveable { mutableIntStateOf(PIECE) }
    val zone = ZoneId.systemDefault()
    val days = remember(entries, shown, zone) { historyDays(entries.takeLast(shown), zone) }
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    days.forEach { Day(it, today) }
    if (shown < entries.size) {
        Spacer(Modifier.height(16.dp))
        SecondaryButton(stringResource(R.string.history_more)) { shown += PIECE }
    }
    Footnote(stringResource(R.string.history_footnote))
}

@Composable
private fun Day(day: HistoryDay, today: LocalDate) {
    SectionTitle(
        when (day.date) {
            today -> stringResource(R.string.today)
            today.minusDays(1) -> stringResource(R.string.yesterday)
            else -> dateText(day.entries.first().timeMs)
        },
    )
    Group {
        day.entries.forEachIndexed { i, entry ->
            if (i > 0) RowDivider(16.dp)
            Event(entry)
        }
    }
}

@Composable
private fun Event(entry: HistoryEntry) {
    val line = historyLine(entry)
    val title = if (line.over != null) stringResource(line.title, stringResource(line.over)) else stringResource(line.title)
    val time = timeText(entry.timeMs)
    val stacked = largeText
    val style = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (!stacked) Text(time, Modifier.width(82.dp), Sim.colors.textSecondary, style = style.bodyMedium)
        Column(Modifier.weight(1f)) {
            if (stacked) Text(time, color = Sim.colors.textSecondary, style = style.bodyMedium)
            Text(title, color = Sim.colors.text, style = style.bodyMedium)
            if (line.reason != null) Text(stringResource(line.reason), Modifier.padding(top = 2.dp), Sim.colors.textSecondary, style = style.bodySmall)
        }
    }
}

/** A long page is drawn piece by piece. */
private const val PIECE = 50
