package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.server.SilenceReport
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.SoundTestUi
import dev.simbridge.ui.theme.Sim

/** How this phone is kept silent in calls on the iPhone: what is known about it, and a test that the user starts in a call. */
@Composable
internal fun SoundTestScreen(facts: Facts, actions: Actions, back: () -> Unit) {
    DisposableEffect(Unit) {
        actions.showSoundTest(true)
        onDispose { actions.showSoundTest(false) }
    }
    val silence = facts.silence
    val report = silence.report ?: SilenceReport()
    val running = report.test == TestState.RUNNING
    var forgetting by rememberSaveable { mutableStateOf(false) }
    Page(
        stringResource(R.string.sound_test_title), back,
        bottom = {
            if (running) SecondaryButton(stringResource(R.string.sound_test_stop), onClick = actions::stopSoundTest)
            else PrimaryButton(stringResource(R.string.sound_test_start), enabled = SoundTestUi.why(silence.unavailable) == null, onClick = actions::startSoundTest)
        },
    ) {
        Body(stringResource(R.string.sound_test_text), Modifier.padding(bottom = 16.dp))
        if (running) Running(report) else Steps(silence)
        Results(report, running, actions)
        Known(silence)
        if (!report.confirmed && SoundTestUi.canForget(report)) {
            Spacer(Modifier.height(12.dp))
            SecondaryButton(stringResource(R.string.sound_test_forget)) { forgetting = true }
        }
    }
    if (forgetting) {
        Confirmation(
            stringResource(R.string.sound_test_forget_question), stringResource(R.string.sound_test_forget_text), stringResource(R.string.sound_test_forget),
            onConfirm = actions::forgetSilence, onDismiss = { forgetting = false },
        )
    }
}

@Composable
private fun Steps(silence: Facts.Silence) {
    Group {
        listOf(Glyphs.Call to R.string.sound_test_call, Glyphs.Sound to R.string.sound_test_speak, Glyphs.Mute to R.string.sound_test_listen).forEachIndexed { i, (glyph, text) ->
            if (i > 0) RowDivider()
            Entry(stringResource(text), glyph)
        }
    }
    SoundTestUi.why(silence.unavailable)?.let { Footnote(stringResource(it)) }
    Footnote(stringResource(R.string.sound_test_note))
}

@Composable
private fun Running(report: SilenceReport) {
    val seconds = ((report.leftMs + 999) / 1_000).toInt()
    Group {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                stringResource(report.step?.let(SoundTestUi::step) ?: R.string.sound_test_between), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                Sim.colors.text, style = MaterialTheme.typography.titleMedium,
            )
            Text(pluralStringResource(R.plurals.sound_test_left, seconds, seconds), Modifier.padding(top = 4.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
    }
    Footnote(stringResource(R.string.sound_test_going))
}

@Composable
private fun Results(report: SilenceReport, running: Boolean, actions: Actions) {
    if (report.results.isEmpty() && report.test !in SoundTestUi.ENDED) return
    SectionTitle(stringResource(R.string.sound_test_results))
    SoundTestUi.ended(report.test)?.let { Body(stringResource(it), Modifier.padding(bottom = 12.dp)) }
    if (report.results.isEmpty()) return
    Group {
        report.results.entries.forEachIndexed { i, (step, result) ->
            if (i > 0) RowDivider(16.dp)
            Entry(stringResource(SoundTestUi.step(step)), detail = stringResource(SoundTestUi.outcome(step, result.outcome)))
            if (!running && !report.confirmed && step in SoundTestUi.ASKED && result.outcome == TestOutcome.WORKS) Heard(step, actions)
        }
    }
}

/** Only a person can say it. */
@Composable
private fun Heard(step: TestStep, actions: Actions) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        Text(stringResource(R.string.sound_test_heard), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
            PillButton(stringResource(R.string.sound_test_heard_silent)) { actions.heardSilence(step, true) }
            PillButton(stringResource(R.string.sound_test_heard_sound), primary = false) { actions.heardSilence(step, false) }
        }
    }
}

@Composable
private fun Known(silence: Facts.Silence) {
    val report = silence.report
    SectionTitle(stringResource(R.string.sound_test_known))
    Group {
        when {
            silence.known && (report == null || report.confirmed) -> Entry(stringResource(R.string.sound_test_confirmed), Glyphs.Check, detail = stringResource(R.string.sound_test_confirmed_text))
            report == null -> Entry(stringResource(R.string.sound_test_nothing), Glyphs.Info, detail = stringResource(R.string.silence_unknown))
            else -> {
                report.ways.entries.forEachIndexed { i, (way, known) ->
                    if (i > 0) RowDivider(16.dp)
                    Entry(stringResource(SoundTestUi.step(way)), detail = stringResource(SoundTestUi.known(known)))
                }
                RowDivider(16.dp)
                Entry(stringResource(R.string.sound_test_step_mic), detail = stringResource(SoundTestUi.mic(report.mic)))
            }
        }
    }
    if (silence.hopeless) Footnote(stringResource(R.string.silence_none))
    if (report?.confirmed != true) Footnote(stringResource(R.string.sound_test_system))
}
