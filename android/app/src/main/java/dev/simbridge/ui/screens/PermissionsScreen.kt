package dev.simbridge.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.LinkTexts
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.CheckMark
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.IconTile
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.theme.Sim

/** Nine questions of Android, each after its own tap, with the reason beside it. */
@Composable
internal fun PermissionsScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    val all = PermissionStep.entries
    val granted = all.count(facts::granted)
    var confirming by rememberSaveable { mutableStateOf(false) }
    Page(stringResource(R.string.perm_headline), back) {
        Body(
            if (granted == all.size) stringResource(R.string.perm_all) else stringResource(R.string.perm_progress, granted, all.size),
            Modifier.padding(bottom = 20.dp),
        )
        all.forEachIndexed { i, step ->
            if (i > 0) Spacer(Modifier.height(12.dp))
            PermissionCard(step, facts.permissions[step] ?: Facts.Permission(PermissionStep.State.ASK), actions)
        }
        Spacer(Modifier.height(12.dp))
        Group { SleepEntry(facts, open) }
        Footnote(stringResource(R.string.perm_footnote))

        SectionTitle(stringResource(R.string.perm_optional))
        Group {
            Question(
                stringResource(R.string.call_control), Glyphs.Dialer, facts.callControl, null, stringResource(R.string.call_control_reason),
                note = if (facts.callControl) null else stringResource(LinkTexts.callControl(false, facts.server.state, facts.versions)),
                button = stringResource(R.string.perm_allow).takeIf { !facts.callControl && facts.versions.callControl && facts.server.state == Supervisor.State.CONNECTED },
            ) { confirming = true }
        }
    }
    if (confirming) {
        Confirmation(
            stringResource(R.string.call_control_question), stringResource(R.string.call_control_explanation), stringResource(R.string.perm_allow_now),
            onConfirm = actions::grantCallControl, onDismiss = { confirming = false },
        )
    }
}

@Composable
private fun PermissionCard(step: PermissionStep, permission: Facts.Permission, actions: Actions) {
    val granted = permission.state == PermissionStep.State.GRANTED
    Group {
        Question(
            stringResource(step.title), glyph(step), granted, stringResource(R.string.perm_step_of, step.ordinal + 1, PermissionStep.entries.size),
            stringResource(step.reason),
            note = when {
                permission.state == PermissionStep.State.SETTINGS -> stringResource(R.string.perm_in_settings)
                permission.refused -> stringResource(R.string.perm_refused)
                else -> null
            },
            button = when (permission.state) {
                PermissionStep.State.GRANTED -> null
                PermissionStep.State.ASK -> stringResource(if (permission.refused) R.string.perm_ask_again else R.string.perm_allow)
                PermissionStep.State.SETTINGS -> stringResource(R.string.perm_open_settings)
            },
        ) { if (permission.state == PermissionStep.State.SETTINGS) actions.openPermissionSettings(step) else actions.ask(step) }
    }
}

@Composable
private fun Question(title: String, glyph: ImageVector, granted: Boolean, step: String?, reason: String, note: String?, button: String?, onClick: () -> Unit) {
    val state = stringResource(if (granted) R.string.perm_granted else R.string.perm_missing)
    // What is allowed only needs its name; a tap shows the reason again.
    var shown by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().then(
            if (granted) Modifier.clickable(onClickLabel = stringResource(if (shown) R.string.show_less else R.string.show_reason)) { shown = !shown } else Modifier,
        ).padding(16.dp),
    ) {
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = !granted) { stateDescription = state }, verticalAlignment = Alignment.CenterVertically) {
            IconTile(glyph, filled = granted)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(title, Modifier.semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleMedium)
                if (step != null) Text(step, color = Sim.colors.textTertiary, style = MaterialTheme.typography.bodySmall)
            }
            CheckMark(granted)
        }
        if (!granted || shown) Text(reason, Modifier.padding(top = 10.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        if (note != null) Text(note, Modifier.padding(top = 8.dp), Sim.colors.warning.takeIf { button != null && !granted } ?: Sim.colors.textTertiary, style = MaterialTheme.typography.bodyMedium)
        if (button != null) Box(Modifier.padding(top = 14.dp)) { PillButton(button, label = "$button $title", onClick = onClick) }
    }
}

private fun glyph(step: PermissionStep): ImageVector = when (step) {
    PermissionStep.BLUETOOTH -> Glyphs.Bluetooth
    PermissionStep.SMS -> Glyphs.Message
    PermissionStep.PHONE -> Glyphs.Sim
    PermissionStep.ANSWER_CALLS -> Glyphs.Call
    PermissionStep.PLACE_CALLS -> Glyphs.Dial
    PermissionStep.CALL_LOG -> Glyphs.Clock
    PermissionStep.CONTACTS -> Glyphs.Person
    PermissionStep.SAVE_CONTACTS -> Glyphs.Plus
    PermissionStep.NOTIFICATIONS -> Glyphs.Bell
}
