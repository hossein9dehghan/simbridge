package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.adb.AdbSetupState
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BuildNumberPicture
import dev.simbridge.ui.components.CodePicture
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.HelperPicture
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.WirelessDebuggingPicture
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.Pairing
import dev.simbridge.ui.model.Sound
import dev.simbridge.ui.model.SoundStep
import dev.simbridge.ui.model.sound
import dev.simbridge.ui.model.soundGuide
import dev.simbridge.ui.theme.Sim

/** Call audio, step by step, for somebody who has never heard of developer options. */
@Composable
internal fun GuideScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit, renew: Boolean = false) {
    val ui = soundGuide(facts)
    val sound = sound(facts)
    if (sound == Sound.NotThere) {
        Page(stringResource(R.string.link_call_audio), back) { Body(soundSentence(sound)) }
        return
    }
    // The current step is open; any other can be looked at too.
    var looked by rememberSaveable { mutableStateOf(if (renew) SoundStep.PAIR else null) }
    val ready = sound == Sound.Ready
    Page(
        stringResource(if (renew) R.string.key_title else if (ready) R.string.guide_done_title else R.string.guide_title), back,
        bottom = if (ready) ({ PrimaryButton(stringResource(R.string.done), onClick = back) }) else null,
    ) {
        if (renew) {
            Body(stringResource(R.string.key_renew_text), Modifier.padding(bottom = 20.dp))
        } else if (ready) {
            Body(stringResource(R.string.guide_done_text), Modifier.padding(bottom = 20.dp))
            HelperPicture()
            Spacer(Modifier.height(28.dp))
        } else {
            Why()
            Spacer(Modifier.height(28.dp))
        }
        SoundStep.entries.forEachIndexed { i, step ->
            val done = step in ui.done
            val current = step == ui.current
            val shown = current || looked == step
            Step(
                i + 1, done, current, last = i == SoundStep.entries.lastIndex, title = stringResource(title(step)),
                onClick = ({ looked = if (looked == step) null else step }).takeIf { !current },
            ) {
                if (shown) {
                    Column(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.spacedBy(14.dp)) { Content(step, facts, ui.pairing, sound, actions, open) }
                }
            }
        }
    }
}

/** Honest about what this is for, and what it opens. */
@Composable
private fun Why() {
    Body(stringResource(R.string.why_text), Modifier.padding(bottom = 20.dp))
    HelperPicture()
    Spacer(Modifier.height(16.dp))
    var more by rememberSaveable { mutableStateOf(false) }
    Group {
        Column(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Fact(R.string.why_what, R.string.why_what_text)
            if (more) {
                Fact(R.string.why_wireless, R.string.why_wireless_text)
                Fact(R.string.why_risk, R.string.why_risk_text)
                Fact(R.string.why_undo, R.string.why_undo_text)
            }
            PlainButton(stringResource(if (more) R.string.show_less else R.string.why_more), color = Sim.colors.textSecondary, inset = 0.dp) { more = !more }
        }
    }
}

@Composable
private fun Fact(title: Int, text: Int) = Column(Modifier.semantics(mergeDescendants = true) {}) {
    Text(stringResource(title), color = Sim.colors.text, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(text), Modifier.padding(top = 2.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Words(text: String) = Text(text, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun Content(step: SoundStep, facts: Facts, pairing: Pairing, sound: Sound, actions: Actions, open: (String) -> Unit) {
    when (step) {
        SoundStep.WIFI -> {
            Words(stringResource(R.string.guide_wifi_text))
            if (!facts.wifi) PrimaryButton(stringResource(R.string.open_wifi), onClick = actions::openWifi)
        }
        SoundStep.NOTIFICATIONS -> {
            Words(stringResource(R.string.guide_notifications_text))
            if (!facts.codeNotifications) PrimaryButton(stringResource(R.string.guide_notifications_button), onClick = actions::allowCodeNotifications)
        }
        SoundStep.DEVELOPER -> {
            BuildNumberPicture()
            Words(stringResource(if (samsung) R.string.guide_developer_samsung_text else R.string.guide_developer_text))
            Words(stringResource(R.string.guide_developer_after))
            if (facts.developerOptions != true) PrimaryButton(stringResource(R.string.open_about_phone), onClick = actions::openAboutPhone)
        }
        SoundStep.WIRELESS -> {
            WirelessDebuggingPicture()
            Words(stringResource(R.string.guide_wireless_text))
            if (facts.wirelessDebugging != true) PrimaryButton(stringResource(R.string.open_developer_options), onClick = actions::openDeveloperOptions)
        }
        SoundStep.PAIR -> {
            CodePicture()
            Words(stringResource(R.string.guide_pair_text))
            val working = facts.setup.phase == AdbSetupState.Phase.WORKING
            if (pairing != Pairing.IDLE && pairing != Pairing.DONE) {
                Text(
                    pairingSentence(pairing), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    if (working && pairing != Pairing.WRONG_CODE && pairing != Pairing.DIALOG_CLOSED) Sim.colors.text else Sim.colors.warning,
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            if (working) {
                when (pairing) {
                    Pairing.WAITING_FOR_DIALOG, Pairing.DIALOG_CLOSED -> PrimaryButton(stringResource(R.string.open_developer_options), onClick = actions::openDeveloperOptions)
                    // The next move is in the notifications; the dialog is open already.
                    else -> Unit
                }
                SecondaryButton(stringResource(R.string.setup_stop), onClick = actions::stopPairing)
            } else {
                PrimaryButton(stringResource(if (pairing == Pairing.IDLE || pairing == Pairing.DONE) R.string.guide_pair_button else R.string.try_again), enabled = facts.wifi, onClick = actions::startPairing)
            }
        }
        SoundStep.START -> {
            Words(stringResource(R.string.guide_start_text))
            when (sound) {
                Sound.Off -> PrimaryButton(stringResource(R.string.turn_on), onClick = actions::startSound)
                Sound.Starting, Sound.Stopping -> PrimaryButton(soundWord(sound), busy = true) {}
                Sound.NotThere -> Unit
                Sound.Ready -> SecondaryButton(stringResource(R.string.link_call_audio)) { open(Route.SOUND) }
                is Sound.Problem -> {
                    Text(soundSentence(sound), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Sim.colors.warning, style = MaterialTheme.typography.titleSmall)
                    PrimaryButton(stringResource(R.string.try_again), onClick = actions::restartSound)
                }
            }
        }
    }
}

private fun title(step: SoundStep) = when (step) {
    SoundStep.WIFI -> R.string.guide_wifi
    SoundStep.NOTIFICATIONS -> R.string.guide_notifications
    SoundStep.DEVELOPER -> R.string.guide_developer
    SoundStep.WIRELESS -> R.string.guide_wireless
    SoundStep.PAIR -> R.string.guide_pair
    SoundStep.START -> R.string.guide_start
}
