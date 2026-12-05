package dev.simbridge.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.CheckupUi
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.theme.Sim

/** What SimBridge needs on this phone, what is missing, and the way to each. The iPhone gets the same as numbers. */
@Composable
internal fun CheckupScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    val missing = CheckupUi.open(facts.checkup)
    val fine = CheckupUi.fine(facts.checkup)
    val count = CheckupUi.count(facts.checkup)
    Page(stringResource(R.string.checkup_title), back) {
        Body(
            if (count == 0) stringResource(R.string.checkup_all) else pluralStringResource(R.plurals.checkup_count, count, count),
            Modifier.padding(bottom = 20.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        missing.forEachIndexed { i, item ->
            if (i > 0) Spacer(Modifier.height(12.dp))
            Missing(item, facts, actions, open)
        }
        if (fine.isNotEmpty()) {
            SectionTitle(stringResource(R.string.checkup_fine))
            Group {
                fine.forEachIndexed { i, item ->
                    if (i > 0) RowDivider(16.dp)
                    Entry(stringResource(CheckupUi.title(item.check)), value = age(item) ?: stringResource(R.string.checkup_ok))
                }
            }
        }

        SectionTitle(stringResource(R.string.checkup_test))
        Group {
            TEST.forEachIndexed { i, (glyph, text) ->
                if (i > 0) RowDivider()
                Entry(stringResource(text), glyph)
            }
        }
        Footnote(stringResource(R.string.checkup_test_note))
        Spacer(Modifier.height(12.dp))
        Group {
            if (facts.versions.helper) {
                Entry(stringResource(R.string.sound_test_title), Glyphs.Sound, detail = stringResource(R.string.sound_test_entry)) { open(Route.SOUND_TEST) }
                RowDivider()
            }
            Entry(stringResource(R.string.report_title), Glyphs.Document, detail = stringResource(R.string.report_entry)) { open(Route.REPORT) }
        }
        Footnote(stringResource(R.string.checkup_phone, "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.RELEASE))
    }
}

@Composable
private fun Missing(item: CheckupItem, facts: Facts, actions: Actions, open: (String) -> Unit) {
    val problem = item.severity == Severity.PROBLEM
    val title = stringResource(CheckupUi.title(item.check))
    Group {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                Glyph(
                    if (item.severity == Severity.NOTE) Glyphs.Info else Glyphs.Warning, Modifier.size(24.dp),
                    if (problem) Sim.colors.warning else Sim.colors.text,
                )
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(title, Modifier.semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleMedium)
                    Text(
                        age(item) ?: stringResource(CheckupUi.severity(item.severity)),
                        color = if (problem) Sim.colors.warning else Sim.colors.textSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Text(stringResource(CheckupUi.text(item)), Modifier.padding(top = 10.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
            CheckupUi.fix(item)?.let { fix ->
                val word = stringResource(fix.word)
                Box(Modifier.padding(top = 14.dp)) { PillButton(word, label = "$word $title") { CheckupUi.run(fix, facts.adbPaired, actions, open) } }
            }
        }
    }
}

/** How old the pairing with Wireless debugging is, where that counts. */
@Composable
private fun age(item: CheckupItem): String? =
    if (item.check != Check.HELPER_KEY || item.value == 0) null else pluralStringResource(R.plurals.checkup_days, item.value, item.value)

private val TEST = listOf(
    Glyphs.Call to R.string.checkup_test_call,
    Glyphs.Bell to R.string.checkup_test_answer,
    Glyphs.Sound to R.string.checkup_test_speak,
    Glyphs.Checkup to R.string.checkup_test_look,
)
