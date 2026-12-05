package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.Mono
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts

/** A problem report: the user sees all of it, and only the user's hand takes it out of this phone. The text is English, for whoever helps. */
@Composable
internal fun ReportScreen(report: Facts.Report, allowed: Boolean, actions: Actions, back: () -> Unit) {
    LaunchedEffect(Unit) { actions.makeReport() }
    var asking by rememberSaveable { mutableStateOf(false) }
    Page(
        stringResource(R.string.report_title), back,
        bottom = (report as? Facts.Report.Made)?.let { made ->
            {
                PrimaryButton(stringResource(R.string.report_share)) { actions.shareReport(made.text) }
                Spacer(Modifier.height(8.dp))
                SecondaryButton(stringResource(R.string.report_copy)) { actions.copyReport(made.text) }
            }
        },
    ) {
        Body(stringResource(R.string.report_text))
        Spacer(Modifier.height(16.dp))
        when (report) {
            Facts.Report.Unread -> Group { LoadingRow() }
            Facts.Report.Failed -> {
                Body(stringResource(R.string.report_failed), Modifier.padding(bottom = 16.dp))
                SecondaryButton(stringResource(R.string.try_again), onClick = actions::makeReport)
            }
            is Facts.Report.Made -> Group {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    SelectionContainer { Column(Modifier.fillMaxWidth().padding(16.dp)) { Mono(report.text) } }
                }
            }
        }
        Footnote(stringResource(R.string.report_never))
        SectionTitle(stringResource(R.string.report_iphone))
        Group { SwitchEntry(stringResource(R.string.report_allow), Glyphs.Document, stringResource(R.string.report_allow_text), allowed) { if (it) asking = true else actions.allowReport(false) } }
    }
    if (asking) {
        Confirmation(
            stringResource(R.string.report_allow_question), stringResource(R.string.report_allow_question_text), stringResource(R.string.perm_allow_now),
            onConfirm = { actions.allowReport(true) }, onDismiss = { asking = false },
        )
    }
}
