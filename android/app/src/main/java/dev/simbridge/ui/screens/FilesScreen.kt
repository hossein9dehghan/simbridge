package dev.simbridge.ui.screens

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.link.files.FileTransfer
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.IconTile
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.components.numeral
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.FilesUi
import dev.simbridge.ui.theme.Sim

/** Files between the phones: what is asked, what is on its way, what came. */
@Composable
internal fun FilesScreen(facts: Facts, actions: Actions, back: () -> Unit) {
    val files = facts.link.files
    val asking = FilesUi.asking(files)
    val open = FilesUi.open(files)
    val over = FilesUi.over(files)
    Page(stringResource(R.string.files_title), back) {
        Body(stringResource(R.string.files_text), Modifier.padding(bottom = 20.dp))
        asking.forEach { file ->
            Group(Modifier.padding(bottom = 12.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(12.dp)) {
                    FileRow(file)
                    PrimaryButton(stringResource(R.string.files_accept)) { actions.answerFile(file, true) }
                    SecondaryButton(stringResource(R.string.files_refuse)) { actions.answerFile(file, false) }
                }
            }
        }
        if (open.isNotEmpty()) {
            SectionTitle(stringResource(R.string.files_open))
            Group {
                open.forEachIndexed { i, file ->
                    if (i > 0) RowDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(8.dp)) {
                        FileRow(file)
                        FilesUi.percent(file)?.let { percent ->
                            LinearProgressIndicator(
                                progress = { percent / 100f }, Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clearAndSetSemantics {}, color = Sim.colors.text, trackColor = Sim.colors.surfaceMuted,
                            )
                        }
                        Row(Modifier.align(Alignment.End)) { PlainButton(stringResource(R.string.cancel), color = Sim.colors.danger) { actions.cancelFile(file) } }
                    }
                }
            }
        }
        if (over.isNotEmpty()) {
            SectionTitle(stringResource(R.string.files_over))
            Group {
                over.forEachIndexed { i, file ->
                    if (i > 0) RowDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        FileRow(file)
                        Row(Modifier.align(Alignment.End)) { PlainButton(stringResource(R.string.files_dismiss), color = Sim.colors.textSecondary) { actions.dismissFile(file) } }
                    }
                }
            }
        }
        if (files.any { it.incoming && it.over } && facts.versions.downloads) {
            Row(Modifier.padding(top = 12.dp)) { PillButton(stringResource(R.string.files_open_downloads), primary = false, onClick = actions::openDownloads) }
        }
        SectionTitle(stringResource(R.string.files_settings))
        Group { SwitchEntry(stringResource(R.string.files_accept_all), Glyphs.Check, stringResource(R.string.files_accept_all_text), facts.extras.acceptAll, actions::acceptAllFiles) }
        Footnote(stringResource(dev.simbridge.ui.OldAndroidTexts.filesHow(facts.versions)))
        Footnote(stringResource(R.string.files_limits))
    }
}

@Composable
private fun FileRow(file: FileTransfer) {
    val context = LocalContext.current
    val size = Formatter.formatShortFileSize(context, file.size)
    val percent = FilesUi.percent(file)?.let { numeral(it) }
    val state = stringResource(FilesUi.word(file))
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        IconTile(if (file.incoming) Glyphs.Document else Glyphs.Share)
        Column(Modifier.weight(1f)) {
            Text(file.name, color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (percent == null) stringResource(R.string.files_line, size, state) else stringResource(R.string.files_line_percent, size, state, percent),
                Modifier.padding(top = 2.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
