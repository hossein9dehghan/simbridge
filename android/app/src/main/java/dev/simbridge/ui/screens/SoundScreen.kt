package dev.simbridge.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.adb.AdbSetupState
import dev.simbridge.server.Did
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.CheckMark
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Mono
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.Pairing
import dev.simbridge.ui.model.Restart
import dev.simbridge.ui.model.Sound
import dev.simbridge.ui.model.restart
import dev.simbridge.ui.model.pairing
import dev.simbridge.ui.model.sound
import dev.simbridge.ui.theme.Sim

/** Call audio: does it work, what helps, and everything behind it. */
@Composable
internal fun SoundScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    val sound = sound(facts)
    var confirming by rememberSaveable { mutableStateOf(false) }
    var renewing by rememberSaveable { mutableStateOf(false) }
    Page(stringResource(R.string.link_call_audio), back) {
        Group {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    Glyph(
                        if (sound is Sound.Problem) Glyphs.Warning else Glyphs.Sound, Modifier.size(30.dp),
                        if (sound is Sound.Problem) Sim.colors.warning else Sim.colors.text,
                    )
                    Title(soundWord(sound), Modifier.padding(top = 12.dp), large = false)
                    Body(soundSentence(sound), Modifier.padding(top = 6.dp))
                }
                if (sound != Sound.NotThere) Spacer(Modifier.height(18.dp))
                when (sound) {
                    Sound.NotThere -> Unit
                    Sound.Off -> if (facts.adbPaired) PrimaryButton(stringResource(R.string.turn_on), onClick = actions::startSound) else PrimaryButton(stringResource(R.string.call_audio_button)) { open(Route.GUIDE) }
                    Sound.Starting -> PrimaryButton(stringResource(R.string.sound_starting), busy = true) {}
                    Sound.Stopping -> PrimaryButton(stringResource(R.string.sound_stopping), busy = true) {}
                    Sound.Ready -> SecondaryButton(stringResource(R.string.restart), onClick = actions::restartSound)
                    is Sound.Problem -> {
                        PrimaryButton(stringResource(fixWord(sound))) { fixSound(sound, actions, open) }
                        if (fixWord(sound) != R.string.try_again) {
                            Spacer(Modifier.height(8.dp))
                            SecondaryButton(stringResource(R.string.try_again), onClick = actions::restartSound)
                        }
                    }
                }
                if (facts.server.wanted) {
                    Spacer(Modifier.height(8.dp))
                    SecondaryButton(stringResource(R.string.turn_off), onClick = actions::stopSound)
                }
            }
        }

        if (sound == Sound.NotThere) {
            dev.simbridge.ui.OldAndroidTexts.soundNotes(facts.versions).forEach { Footnote(stringResource(it)) }
            return@Page
        }
        if (!facts.versions.captureKnown) Footnote(stringResource(R.string.capture_unconfirmed))

        SectionTitle(stringResource(R.string.silence_title))
        Group {
            val silence = facts.silence
            SwitchEntry(
                stringResource(R.string.silence_switch), Glyphs.Mute,
                stringResource(if (silence.known) R.string.silence_switch_text else if (silence.hopeless) R.string.silence_none else R.string.silence_unknown), silence.on, actions::silencePhone,
            )
            RowDivider()
            Entry(stringResource(R.string.sound_test_title), Glyphs.Checkup, detail = stringResource(R.string.sound_test_entry)) { open(Route.SOUND_TEST) }
            RowDivider()
            SwitchEntry(stringResource(R.string.dark_switch), Glyphs.Moon, stringResource(R.string.dark_switch_text), facts.darkScreen, actions::darkScreen)
        }

        SectionTitle(stringResource(R.string.needs_title))
        Group {
            Need(stringResource(R.string.need_wifi), facts.wifi, actions::openWifi)
            RowDivider(58.dp)
            Need(stringResource(R.string.android_developer_options), facts.developerOptions, actions::openDeveloperOptions)
            RowDivider(58.dp)
            Need(stringResource(R.string.android_wireless_debugging), facts.wirelessDebugging, actions::openDeveloperOptions)
            RowDivider(58.dp)
            Need(stringResource(R.string.perm_notifications), facts.codeNotifications, actions::allowCodeNotifications)
        }
        Footnote(stringResource(R.string.needs_text))

        SectionTitle(stringResource(R.string.pairing_title))
        Group {
            Entry(stringResource(R.string.call_audio_button), Glyphs.Guide, detail = stringResource(R.string.guide_entry_text)) { open(Route.GUIDE) }
            RowDivider()
            val working = facts.setup.phase == AdbSetupState.Phase.WORKING
            if (working) {
                Entry(stringResource(R.string.setup_stop), Glyphs.Close, detail = pairingSentence(pairing(facts.setup)), chevron = false, onClick = actions::stopPairing)
            } else {
                Entry(
                    stringResource(R.string.test_connection), Glyphs.Refresh,
                    detail = if (facts.setup.phase == AdbSetupState.Phase.IDLE) stringResource(R.string.test_connection_text) else testSentence(pairing(facts.setup)),
                    chevron = false, onClick = actions::testConnection,
                )
                if (facts.setup.phase != AdbSetupState.Phase.IDLE) {
                    RowDivider()
                    Entry(stringResource(R.string.clear_result), Glyphs.Close, chevron = false, onClick = actions::stopPairing)
                }
            }
        }

        AfterRestart(facts, sound, actions, open, renew = { renewing = true }) { confirming = true }

        Technical(facts, actions)
    }
    if (renewing) {
        Confirmation(
            stringResource(R.string.renew_question), stringResource(R.string.renew_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.renewKey(true) }, onDismiss = { renewing = false },
        )
    }
    if (confirming) {
        Confirmation(
            stringResource(R.string.secure_question), stringResource(R.string.secure_explanation), stringResource(R.string.perm_allow_now),
            onConfirm = actions::grantSecureSettings, onDismiss = { confirming = false },
        )
    }
}

@Composable
private fun renewSentence(facts: Facts): String {
    val r = facts.renewal
    val plain = stringResource(R.string.renew_text)
    return when {
        !r.on -> plain
        r.failed -> stringResource(R.string.renew_failed)
        r.renewedMs > 0 -> stringResource(R.string.renew_done, dateText(r.renewedMs))
        else -> stringResource(R.string.renew_waiting)
    }
}

/** What comes back by itself when this phone restarts, what SimBridge did with Wireless debugging for it, and what stays to do. */
@Composable
private fun AfterRestart(facts: Facts, sound: Sound, actions: Actions, open: (String) -> Unit, renew: () -> Unit, confirm: () -> Unit) {
    val restart = restart(facts)
    SectionTitle(stringResource(R.string.after_restart_title))
    Group {
        if (facts.recovery.missed) {
            Entry(stringResource(R.string.restart_missed), Glyphs.Warning, detail = stringResource(R.string.restart_missed_text)) { open(Route.SLEEP) }
            RowDivider()
        }
        when (restart) {
            Restart.NOT_ALLOWED -> Entry(
                stringResource(R.string.secure_title), Glyphs.Lock, detail = stringResource(if (sound == Sound.Ready) R.string.secure_off else R.string.secure_no_server),
                onClick = confirm.takeIf { sound == Sound.Ready },
            )
            Restart.TURNED_OFF, Restart.BY_ITSELF -> SwitchEntry(
                stringResource(R.string.restart_switch), Glyphs.Refresh, stringResource(if (restart == Restart.BY_ITSELF) R.string.restart_switch_on else R.string.restart_switch_off),
                on = restart == Restart.BY_ITSELF,
            ) { if (it) confirm() else actions.stopRecovery() }
        }
        when (facts.recovery.did) {
            Did.NOTHING -> null
            Did.TURNED_ON -> R.string.did_turned_on
            Did.MOMENT -> R.string.did_moment
            Did.OFF_AGAIN -> R.string.did_off_again
        }?.let {
            RowDivider()
            Entry(stringResource(R.string.did_title), Glyphs.Info, detail = stringResource(it))
        }
        if (facts.adbPaired && facts.recovery.pairingExpires != false) {
            RowDivider()
            SwitchEntry(stringResource(R.string.renew_switch), Glyphs.Clock, renewSentence(facts), facts.renewal.on) { if (it) renew() else actions.renewKey(false) }
        }
        if (facts.recovery.pairingExpires == true && facts.adbPaired) {
            RowDivider()
            Entry(stringResource(R.string.expires_title), Glyphs.Clock, detail = stringResource(R.string.expires_text), onClick = actions::openDeveloperOptions)
        }
    }
    Footnote(stringResource(R.string.after_restart_unlock))
    Footnote(stringResource(if (restart == Restart.BY_ITSELF) R.string.after_restart_by_itself else R.string.after_restart_by_hand))
    if (samsung) Footnote(stringResource(R.string.after_restart_samsung))
}

@Composable
private fun Need(title: String, met: Boolean?, onClick: () -> Unit) {
    val state = stringResource(if (met == null) R.string.unknown else if (met) R.string.switched_on else R.string.switched_off)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) { stateDescription = state }
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        CheckMark(met == true)
        Text(title, Modifier.weight(1f), Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
        Text(state, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

/** What the two services say themselves, in their own words. */
@Composable
private fun Technical(facts: Facts, actions: Actions) {
    var open by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    Spacer(Modifier.height(28.dp))
    Group {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { open = !open }.semantics { stateDescription = state; heading() }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.technical_title), Modifier.weight(1f), Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
            Glyph(Glyphs.Down, Modifier.size(20.dp).rotate(if (open) 180f else 0f), Sim.colors.textTertiary)
        }
        if (open) {
            RowDivider(16.dp)
            SelectionContainer {
                Column(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(10.dp)) {
                    Mono("server  ${facts.server.state}\n${facts.server.detail}")
                    if (facts.server.output.isNotEmpty()) Mono(facts.server.output)
                    Mono("setup  ${facts.setup.phase}\n${facts.setup.message}")
                    if (facts.setup.output.isNotEmpty()) Mono(facts.setup.output)
                    Mono("WRITE_SECURE_SETTINGS  ${if (facts.secureSettings) "granted" else "not granted"}")
                    facts.link.lastEnd?.let { Mono("last connection  ${it.kind}, ${it.reason}") }
                    Mono("permissions  ${PermissionStep.entries.filter(facts::granted).joinToString { it.name }}")
                }
            }
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { SecondaryButton(stringResource(R.string.ask_status), onClick = actions::checkServer) }
        }
    }
    if (open) Footnote(stringResource(R.string.technical_text))
}

@Composable
internal fun pairingSentence(pairing: Pairing): String = stringResource(
    when (pairing) {
        Pairing.IDLE -> R.string.pairing_idle
        Pairing.WAITING_FOR_DIALOG -> R.string.pairing_waiting
        Pairing.ENTER_CODE -> R.string.pairing_enter
        Pairing.WRONG_CODE -> R.string.pairing_wrong
        Pairing.DIALOG_CLOSED -> R.string.pairing_closed
        Pairing.BUSY -> R.string.pairing_busy
        Pairing.DONE -> R.string.pairing_done
        Pairing.NOT_FINISHED -> R.string.pairing_not_finished
        Pairing.NO_WIRELESS_DEBUGGING -> R.string.sound_not_found
        Pairing.NOT_PAIRED -> R.string.sound_not_paired
        Pairing.NOT_ALLOWED -> R.string.pairing_not_allowed
        Pairing.FAILED -> R.string.pairing_failed
    },
)

@Composable
private fun testSentence(pairing: Pairing): String = if (pairing == Pairing.DONE) stringResource(R.string.test_connection_done) else pairingSentence(pairing)
