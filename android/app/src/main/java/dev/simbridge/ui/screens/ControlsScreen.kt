package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Controls
import dev.simbridge.ui.model.ControlsUi
import dev.simbridge.ui.model.Facts

/** Settings of this phone that the iPhone may change: none until the user wants it. */
@Composable
internal fun ControlsScreen(facts: Facts, actions: Actions, back: () -> Unit) {
    val controls = facts.extras.controls
    var asking by rememberSaveable { mutableStateOf(false) }
    Page(stringResource(R.string.controls_title), back) {
        Body(stringResource(R.string.controls_text), Modifier.padding(bottom = 20.dp))
        Group {
            SwitchEntry(stringResource(R.string.controls_switch), Glyphs.Gear, stringResource(R.string.controls_switch_text), controls.on) { if (it) asking = true else actions.allowControls(false) }
            if (controls.on) {
                RowDivider()
                Entry(stringResource(R.string.controls_last), Glyphs.Clock, detail = controls.last?.let { lastText(it) } ?: stringResource(R.string.controls_last_none))
            }
        }
        if (controls.on && !controls.helper) Footnote(stringResource(R.string.controls_no_helper))
        SectionTitle(stringResource(R.string.controls_may))
        Group {
            ControlsUi.groups.forEachIndexed { i, group ->
                if (i > 0) RowDivider()
                Entry(stringResource(group.title), glyph(group), detail = stringResource(group.text))
            }
        }
        Footnote(stringResource(R.string.controls_net_text))
        SectionTitle(stringResource(R.string.controls_never))
        Group { Entry(stringResource(R.string.controls_never_title), Glyphs.Shield, detail = stringResource(R.string.controls_never_text)) }
    }
    if (asking) {
        Confirmation(
            stringResource(R.string.controls_question), stringResource(R.string.controls_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.allowControls(true) }, onDismiss = { asking = false },
        )
    }
}

private fun glyph(group: ControlsUi.Group) = when (group) {
    ControlsUi.Group.NETWORK -> Glyphs.Sim
    ControlsUi.Group.WIFI -> Glyphs.Wifi
    ControlsUi.Group.SOUND -> Glyphs.Bell
    ControlsUi.Group.PHONE -> Glyphs.Moon
    ControlsUi.Group.RESTART -> Glyphs.Refresh
}

/** "Flashlight: on, at 14:05". */
@Composable
private fun lastText(last: Controls.Last): String {
    val what = stringResource(last.name)
    val named = last.word?.let { stringResource(R.string.controls_last_value, what, stringResource(it)) } ?: what
    return stringResource(R.string.controls_last_text, named, timeText(last.atMs))
}
