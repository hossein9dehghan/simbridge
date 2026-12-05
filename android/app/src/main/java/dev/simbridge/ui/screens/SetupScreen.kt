package dev.simbridge.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.FixedText
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.LineState
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.carriedLine
import dev.simbridge.ui.components.numeral
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.SetupStep
import dev.simbridge.ui.model.setup
import dev.simbridge.ui.theme.Sim
import dev.simbridge.link.LinkState

/** The four steps from a new phone to a working one. They hang on the line. */
@Composable
internal fun SetupScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    val ui = setup(facts)
    val finish: (@Composable ColumnScope.() -> Unit)? = if (ui.current == null) ({ PrimaryButton(stringResource(R.string.done), onClick = back) }) else null
    Page(stringResource(if (ui.current == null) R.string.setup_finished else R.string.setup_headline), back, bottom = finish) {
        Body(stringResource(R.string.setup_text), Modifier.padding(bottom = 24.dp))
        ui.steps.forEachIndexed { i, step ->
            val done = step in ui.done
            val current = step == ui.current
            // The other phone finds this one over Bluetooth, so a code shown while it is off cannot work.
            val needsBluetooth = current && step == SetupStep.PAIR && facts.link.bluetooth == LinkState.Bluetooth.ADAPTER_OFF
            Step(i + 1, done, current, last = i == ui.steps.lastIndex, title = stringResource(title(step))) {
                Text(stringResource(if (needsBluetooth) R.string.setup_pair_bluetooth_text else text(step)), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                when {
                    needsBluetooth -> Box(Modifier.padding(top = 14.dp)) { PillButton(stringResource(R.string.task_bluetooth)) { actions.openBluetooth() } }
                    current -> Box(Modifier.padding(top = 14.dp)) { PillButton(stringResource(button(step))) { go(step, actions, open) } }
                    // Pairing needs the link; the rest can be done in any order.
                    done && step != SetupStep.LINK -> Box(Modifier.padding(top = 10.dp)) { PillButton(stringResource(again(step)), primary = false) { see(step, open) } }
                    !done && (step == SetupStep.PERMISSIONS || step == SetupStep.SOUND) -> Box(Modifier.padding(top = 10.dp)) { PillButton(stringResource(button(step)), primary = false) { go(step, actions, open) } }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Group { SleepEntry(facts, open) }
    }
}

private fun title(step: SetupStep) = when (step) {
    SetupStep.PERMISSIONS -> R.string.setup_permissions
    SetupStep.LINK -> R.string.setup_link
    SetupStep.PAIR -> R.string.setup_pair
    SetupStep.SOUND -> R.string.setup_sound
}

private fun text(step: SetupStep) = when (step) {
    SetupStep.PERMISSIONS -> R.string.setup_permissions_text
    SetupStep.LINK -> R.string.setup_link_text
    SetupStep.PAIR -> R.string.setup_pair_text
    SetupStep.SOUND -> R.string.setup_sound_text
}

private fun button(step: SetupStep) = when (step) {
    SetupStep.PERMISSIONS -> R.string.see_permissions
    SetupStep.LINK -> R.string.turn_on
    SetupStep.PAIR -> R.string.pair_show_code
    SetupStep.SOUND -> R.string.see_how
}

private fun again(step: SetupStep) = when (step) {
    SetupStep.PERMISSIONS -> R.string.see_permissions
    SetupStep.LINK -> R.string.turn_on
    SetupStep.PAIR -> R.string.phones_title
    SetupStep.SOUND -> R.string.link_call_audio
}

private fun go(step: SetupStep, actions: Actions, open: (String) -> Unit) = when (step) {
    SetupStep.PERMISSIONS -> open(Route.PERMISSIONS)
    SetupStep.LINK -> actions.turnOn()
    SetupStep.PAIR -> actions.pair()
    SetupStep.SOUND -> open(Route.GUIDE)
}

private fun see(step: SetupStep, open: (String) -> Unit) = when (step) {
    SetupStep.PERMISSIONS -> open(Route.PERMISSIONS)
    SetupStep.LINK, SetupStep.PAIR -> open(Route.IPHONES)
    SetupStep.SOUND -> open(Route.SOUND)
}

/** A step on the line: solid where it is done, dotted after it. */
@Composable
internal fun Step(number: Int, done: Boolean, current: Boolean, last: Boolean, title: String, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = Sim.colors
    val state = stringResource(if (done) R.string.state_done else if (current) R.string.state_current else R.string.state_open)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Column(Modifier.width(40.dp).fillMaxHeight().padding(top = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(40.dp).then(
                    if (done || current) Modifier.background(colors.ink, CircleShape) else Modifier.background(colors.surface, CircleShape).border(1.5.dp, colors.textTertiary, CircleShape),
                ),
                Alignment.Center,
            ) {
                if (done) {
                    Glyph(Glyphs.Check, Modifier.size(22.dp), colors.onInk)
                } else {
                    FixedText(1.2f) {
                        Text(numeral(number), color = if (current) colors.onInk else colors.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
            if (!last) {
                Canvas(Modifier.weight(1f).padding(vertical = 5.dp).width(3.dp)) {
                    val x = size.width / 2
                    carriedLine(if (done) LineState.CARRIED else LineState.IDLE, if (done) colors.text else colors.textTertiary, size.width, Offset(x, x), Offset(x, size.height - x), null)
                }
            }
        }
        Column(Modifier.weight(1f).padding(start = 16.dp, bottom = if (last) 8.dp else 28.dp)) {
            Row(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).heightIn(min = 48.dp)
                    .semantics(mergeDescendants = true) {
                        heading()
                        stateDescription = state
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, Modifier.weight(1f), colors.text, style = MaterialTheme.typography.titleLarge)
                if (onClick != null) Glyph(Glyphs.Down, Modifier.size(20.dp), colors.textTertiary)
            }
            content()
        }
    }
}
