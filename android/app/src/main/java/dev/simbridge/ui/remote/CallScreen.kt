package dev.simbridge.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.call.CallLine
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.CallScreens
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.remote.call.RejectTexts
import dev.simbridge.remote.call.SoundOutput
import dev.simbridge.remote.sync.SoundProblem
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.components.Space
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.theme.Sim
import dev.simbridge.ui.theme.SimTheme

/** What the call screen shows. */
internal data class CallUi(
    val state: CallsState,
    /** Now, on the clock of [LiveCall.connectedAtMs]. */
    val nowMs: Long = 0,
    /** The carrier of the call's SIM, with two of them. */
    val simOf: (Int) -> String? = { null },
    /** Why calls have no sound here, as the SIM phone says. */
    val helper: SoundProblem? = null,
    /** To decline with. */
    val texts: List<String> = emptyList(),
    val trouble: CallProblem? = null,
    /** A conversation can be opened from here. */
    val hasMessages: Boolean = false,
    /** The texts are asked for. */
    val choosesText: Boolean = false,
    /** Before the first call: why the microphone. */
    val asksMicrophone: Boolean = false,
    /** Opens with the keypad. */
    val keypad: Boolean = false,
)

internal interface CallActions {
    fun answer(id: String, holding: Boolean) = Unit
    fun end(id: String) = Unit
    fun chooseText(on: Boolean) = Unit
    fun reject(id: String, text: String) = Unit
    fun mute(id: String, on: Boolean) = Unit
    fun tone(id: String, digit: Char) = Unit
    fun hold(id: String, on: Boolean) = Unit
    fun swap() = Unit
    fun give(id: String) = Unit
    fun take(id: String) = Unit
    fun select(output: SoundOutput) = Unit
    fun speaker(on: Boolean) = Unit
    fun message(number: String) = Unit
    fun allowMicrophone(yes: Boolean) = Unit
    fun dismissTrouble() = Unit
    fun hide() = Unit
}

private val White = Color.White
private val Dim = Color(0xFFC9C9C9)
private val Face = Color(0x33FFFFFF)
internal val Green = Color(0xFF0A7043)
private val Red = Color(0xFFCF2832)

/** The call of this phone: the name on top, round buttons, red to end. Always dark. Of two calls the one that talks; the other one is a line above it. */
@Composable
internal fun CallScreen(ui: CallUi, actions: CallActions) = SimTheme(dark = true) {
    var keypad by rememberSaveable { mutableStateOf(ui.keypad) }
    var tones by rememberSaveable { mutableStateOf("") }
    CompositionLocalProvider(LocalContentColor provides White) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF4A4A4A), Color(0xFF1B1B1B)))).windowInsetsPadding(WindowInsets.safeDrawing)) {
            val least = maxHeight
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = least).padding(horizontal = Space.screen), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = actions::hide), Alignment.Center) {
                        Glyph(Glyphs.Down, Modifier.size(24.dp), White)
                        Label(stringResource(R.string.call_hide))
                    }
                }
                ui.trouble?.let { Trouble(it, actions) }
                val line = ui.state.front
                if (line == null) {
                    Text(stringResource(R.string.call_calling), Modifier.padding(top = 24.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                } else {
                    ui.state.held?.let { Held(it, ui.state.canSwap, actions) }
                    if (ui.state.talking != null) ui.state.ringing?.takeIf { !it.call.isAnswering }?.let { Waiting(it, actions) }
                    val showsKeypad = keypad && line.call.isCarried
                    if (showsKeypad) Dialled(ui, line, tones) else Header(ui, line, actions)
                    Spacer(Modifier.height(24.dp).weight(1f, fill = false))
                    Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        when {
                            showsKeypad -> Keypad(line, actions, { tones += it }) { keypad = false }
                            !line.call.isHere -> Away(line, actions)
                            line.call.state == LiveCall.State.RINGING -> Ringing(ui, line, actions)
                            else -> Controls(ui, line, actions) { keypad = true }
                        }
                    }
                }
            }
        }
        ui.state.ringing?.let { if (ui.choosesText) TextChoice(it, ui.texts, actions) }
        if (ui.asksMicrophone) MicrophoneReason(actions)
    }
}

/** For TalkBack. */
@Composable
private fun Label(text: String) = Box(Modifier.size(1.dp).semantics { contentDescription = text })

@Composable
private fun Trouble(problem: CallProblem, actions: CallActions) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).clip(RoundedCornerShape(16.dp)).background(Face).padding(16.dp)) {
        Text(stringResource(CallTexts.problem(problem)), style = MaterialTheme.typography.bodyMedium)
        PlainButton(stringResource(R.string.call_dismiss), color = White, inset = 0.dp, onClick = actions::dismissTrouble)
    }
}

// ------------------------------------------------------------ who and how

@Composable
private fun name(line: CallLine): String = line.name ?: if (line.call.number.isEmpty()) stringResource(R.string.call_unknown) else CallScreens.number(line.call.number)

@Composable
private fun status(ui: CallUi, line: CallLine): String =
    CallTexts.status(line)?.let { stringResource(it) } ?: CallTexts.time(ui.nowMs - (line.call.connectedAtMs ?: ui.nowMs))

@Composable
private fun Header(ui: CallUi, line: CallLine, actions: CallActions) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(listOfNotNull(ui.simOf(line.call.subscription), status(ui, line)).joinToString(" · "), color = Dim, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(
            name(line), Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall.copy(fontSize = 32.sp, fontWeight = FontWeight.Medium), textAlign = TextAlign.Center,
            maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        if (line.name != null && line.call.number.isNotEmpty()) Text(CallScreens.number(line.call.number), color = Dim, style = MaterialTheme.typography.bodyMedium)
        val state = ui.state
        if (line.call.isCarried) {
            if (state.audio is CallAudioState.Active) state.outputs.current?.let { Text(outputName(it), color = Dim, style = MaterialTheme.typography.bodyMedium) }
            if (line.call.isMuted) Text(stringResource(R.string.call_muted), style = MaterialTheme.typography.bodyMedium)
            CallTexts.way(state)?.let { (name, weak) ->
                val text = if (weak) stringResource(R.string.call_way_weak, stringResource(name)) else stringResource(name)
                val label = stringResource(R.string.call_way_label, text)
                Text(text, Modifier.semantics { contentDescription = label }, color = Dim, style = MaterialTheme.typography.bodySmall)
            }
        }
        for (text in CallTexts.sound(state, line, ui.helper, dev.simbridge.checkup.AndroidCheckup.versions)) Text(stringResource(text), Modifier.widthIn(max = 340.dp), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        if (line.call.isCarried && !state.mayRecord && state.audio is CallAudioState.Active) {
            PlainButton(stringResource(R.string.call_allow_microphone), color = White) { actions.allowMicrophone(true) }
        }
    }
}

@Composable
private fun Dialled(ui: CallUi, line: CallLine, tones: String) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(tones.ifEmpty { " " }, style = MaterialTheme.typography.displaySmall.copy(fontSize = 32.sp), maxLines = 1, overflow = TextOverflow.Clip)
        }
        Text("${name(line)} · ${status(ui, line)}", Modifier.semantics { heading() }, color = Dim, style = MaterialTheme.typography.bodyMedium, maxLines = 2, textAlign = TextAlign.Center)
    }
}

/** The call that waits on hold. A touch takes it back, and puts the other one there. */
@Composable
private fun Held(line: CallLine, canSwap: Boolean, actions: CallActions) {
    val label = stringResource(R.string.call_swap_label)
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(24.dp)).background(Face).clickable(enabled = canSwap, role = Role.Button, onClickLabel = label, onClick = actions::swap)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Glyph(CallGlyphs.Pause, Modifier.size(18.dp), White)
        Text(name(line), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(stringResource(R.string.call_on_hold), color = Dim, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A second call, with its three answers. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Waiting(line: CallLine, actions: CallActions) {
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(24.dp)).background(Face).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.call_incoming_second), color = Dim, style = MaterialTheme.typography.bodyMedium)
        Text(name(line), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice(stringResource(R.string.call_decline), Red, Modifier.weight(1f)) { actions.end(line.id) }
            Choice(stringResource(R.string.call_end_answer), Green, Modifier.weight(1f)) { actions.answer(line.id, false) }
            if (line.canAnswerHolding) Choice(stringResource(R.string.call_hold_answer), Green, Modifier.weight(1f)) { actions.answer(line.id, true) }
        }
    }
}

@Composable
private fun Choice(text: String, color: Color, modifier: Modifier, onClick: () -> Unit) = Box(
    modifier.widthIn(min = 96.dp).clip(RoundedCornerShape(18.dp)).background(color).clickable(role = Role.Button, onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 8.dp), Alignment.Center,
) { Text(text, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center) }

// ------------------------------------------------------------ buttons

/** Three in a row, or one below the other where the text is large. */
@Composable
private fun Buttons(vararg buttons: @Composable (Modifier) -> Unit) {
    if (largeText) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) { buttons.forEach { it(Modifier.fillMaxWidth()) } }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Top) { buttons.forEach { it(Modifier.weight(1f)) } }
    }
}

@Composable
private fun RoundButton(
    text: String, glyph: ImageVector, modifier: Modifier, color: Color = Face, on: Boolean = false, enabled: Boolean = true, label: String? = null, size: Dp = 72.dp, onClick: () -> Unit,
) {
    val touch = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) {
        if (label != null) contentDescription = label
        if (on) selected = true
    }
    val face = Modifier.size(if (largeText) 56.dp else size).background(if (on) White else color, CircleShape)
    if (largeText) {
        Row(
            modifier.clip(RoundedCornerShape(28.dp)).then(touch).alpha(if (enabled) 1f else 0.4f).padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(face, Alignment.Center) { Glyph(glyph, Modifier.size(26.dp), if (on) Color.Black else White) }
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    } else {
        Column(
            modifier.clip(RoundedCornerShape(20.dp)).then(touch).alpha(if (enabled) 1f else 0.4f).padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(face, Alignment.Center) { Glyph(glyph, Modifier.size(30.dp), if (on) Color.Black else White) }
            Text(text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, maxLines = 2)
        }
    }
}

@Composable
private fun End(id: String, modifier: Modifier, actions: CallActions) =
    RoundButton(stringResource(R.string.call_end), CallGlyphs.HangUp, modifier, Red, label = stringResource(R.string.call_end_label)) { actions.end(id) }

@Composable
private fun Ringing(ui: CallUi, line: CallLine, actions: CallActions) {
    if (line.call.isAnswering) return Buttons({ End(line.id, it, actions) })
    if (line.canText) Buttons({ RoundButton(stringResource(R.string.call_message), Glyphs.Message, it, size = 56.dp) { actions.chooseText(true) } })
    Buttons(
        { RoundButton(stringResource(R.string.call_decline), CallGlyphs.HangUp, it, Red) { actions.end(line.id) } },
        { RoundButton(stringResource(R.string.call_answer), Glyphs.Call, it, Green) { actions.answer(line.id, true) } },
    )
}

@Composable
private fun Controls(ui: CallUi, line: CallLine, actions: CallActions, onKeypad: () -> Unit) {
    val call = line.call
    val state = ui.state
    val connected = call.connectedAtMs != null
    Buttons(
        { Audio(state, it, actions) },
        { RoundButton(stringResource(R.string.call_mute), CallGlyphs.Microphone, it, on = call.isMuted, enabled = connected) { actions.mute(call.id, !call.isMuted) } },
        { RoundButton(stringResource(R.string.call_keypad), Glyphs.Dial, it, enabled = connected, onClick = onKeypad) },
    )
    val held = state.held
    // An older SIM phone does not know holding.
    val holds = call.hold != LiveCall.Hold.UNKNOWN || held != null
    val hold: @Composable (Modifier) -> Unit = {
        if (held != null) {
            RoundButton(stringResource(R.string.call_swap), CallGlyphs.Swap, it, enabled = state.canSwap, label = stringResource(R.string.call_swap_label), onClick = actions::swap)
        } else {
            val isHeld = call.state == LiveCall.State.HOLDING
            // Without full call control a touch says what is missing.
            RoundButton(stringResource(R.string.call_hold), CallGlyphs.Pause, it, on = isHeld, enabled = line.canHold || call.hold == LiveCall.Hold.NOT_AVAILABLE) { actions.hold(call.id, !isHeld) }
        }
    }
    val message: @Composable (Modifier) -> Unit = { RoundButton(stringResource(R.string.call_message), Glyphs.Message, it, enabled = call.number.isNotEmpty()) { actions.message(call.number) } }
    val give: @Composable (Modifier) -> Unit = {
        RoundButton(stringResource(R.string.call_sim_phone), Glyphs.Sim, it, enabled = connected && !call.isMoving, label = stringResource(R.string.call_give_label)) { actions.give(call.id) }
    }
    Buttons(*listOfNotNull(if (holds) hold else null, if (ui.hasMessages) message else null, give).toTypedArray())
    Buttons({ End(call.id, it, actions) })
}

@Composable
private fun outputName(output: SoundOutput): String = CallTexts.output(output)?.let { stringResource(it) } ?: output.name

/** A switch for the speaker, and a menu once there is something else. */
@Composable
private fun Audio(state: CallsState, modifier: Modifier, actions: CallActions) {
    val outputs = state.outputs
    val enabled = state.audio is CallAudioState.Active && outputs.all.isNotEmpty()
    if (!outputs.hasAccessory) return RoundButton(stringResource(R.string.call_speaker), CallGlyphs.Speaker, modifier, on = outputs.isSpeaker, enabled = enabled) { actions.speaker(!outputs.isSpeaker) }
    var open by rememberSaveable { mutableStateOf(false) }
    Box(modifier) {
        RoundButton(stringResource(R.string.call_audio), CallGlyphs.Speaker, Modifier.fillMaxWidth(), on = outputs.isSpeaker, enabled = enabled) { open = true }
        DropdownMenu(open, { open = false }, containerColor = Sim.colors.surface) {
            for (output in outputs.all) DropdownMenuItem(
                text = { Text(outputName(output), style = MaterialTheme.typography.bodyLarge) },
                onClick = {
                    open = false
                    actions.select(output)
                },
                trailingIcon = { if (output == outputs.current) Glyph(Glyphs.Check, Modifier.size(20.dp)) },
                modifier = Modifier.heightIn(min = 52.dp).semantics { selected = output == outputs.current },
            )
        }
    }
}

/** The call goes on, on the SIM phone. */
@Composable
private fun Away(line: CallLine, actions: CallActions) = Buttons(
    { RoundButton(stringResource(R.string.call_take), Glyphs.Call, it, Green, enabled = line.canTake) { actions.take(line.id) } },
    { End(line.id, it, actions) },
)

/** Each key a tone in the call; from left to right in every language. */
@Composable
private fun Keypad(line: CallLine, actions: CallActions, onTone: (Char) -> Unit, onHide: () -> Unit) {
    val touch = LocalHapticFeedback.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            for (row in listOf("123", "456", "789", "*0#")) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (key in row) Box(
                    Modifier.size(72.dp).clip(CircleShape).background(Face).clickable(role = Role.Button) {
                        touch.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onTone(key)
                        actions.tone(line.id, key)
                    },
                    Alignment.Center,
                ) { Text(key.toString(), style = MaterialTheme.typography.headlineSmall) }
            }
        }
    }
    Buttons(
        { End(line.id, it, actions) },
        { RoundButton(stringResource(R.string.call_hide_keypad), Glyphs.Down, it, onClick = onHide) },
    )
}

// ------------------------------------------------------------ dialogs

@Composable
private fun TextChoice(line: CallLine, texts: List<String>, actions: CallActions) {
    var own by rememberSaveable { mutableStateOf<String?>(null) }
    fun send(text: String) {
        actions.chooseText(false)
        actions.reject(line.id, text)
    }
    AlertDialog(
        onDismissRequest = { actions.chooseText(false) },
        title = { Text(stringResource(R.string.call_text_title), color = Sim.colors.text, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val written = own
                if (written != null) {
                    OutlinedTextField(written, { own = it.take(RejectTexts.LONGEST) }, Modifier.fillMaxWidth(), minLines = 2)
                } else {
                    for (text in texts) Text(
                        text, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { send(text) }.heightIn(min = 52.dp).padding(vertical = 14.dp, horizontal = 4.dp),
                        color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge,
                    )
                    PlainButton(stringResource(R.string.call_text_own), inset = 4.dp) { own = "" }
                }
            }
        },
        confirmButton = { own?.let { written -> PlainButton(stringResource(R.string.call_text_send), color = Sim.colors.danger) { if (written.isNotBlank()) send(written.trim()) } } },
        dismissButton = { PlainButton(stringResource(R.string.cancel), color = Sim.colors.textSecondary) { actions.chooseText(false) } },
        containerColor = Sim.colors.surface, shape = MaterialTheme.shapes.extraLarge,
    )
}

/** Before Android's own question, the first time. */
@Composable
private fun MicrophoneReason(actions: CallActions) = AlertDialog(
    onDismissRequest = { actions.allowMicrophone(false) },
    title = { Text(stringResource(R.string.call_reason_title), color = Sim.colors.text, style = MaterialTheme.typography.titleLarge) },
    text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(stringResource(R.string.call_reason_text), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium) } },
    confirmButton = { PlainButton(stringResource(R.string.call_reason_allow)) { actions.allowMicrophone(true) } },
    dismissButton = { PlainButton(stringResource(R.string.call_reason_listen), color = Sim.colors.textSecondary) { actions.allowMicrophone(false) } },
    containerColor = Sim.colors.surface, shape = MaterialTheme.shapes.extraLarge,
)

/** The line on the app's other screens while a call is here or rings: "back to the call". Nothing without one. */
@Composable
internal fun CallBanner(state: CallsState, nowMs: Long, onOpen: () -> Unit) {
    if (!state.isHere) return
    val line = state.front ?: return
    val back = stringResource(R.string.call_back)
    Row(
        Modifier.fillMaxWidth().background(Green).clickable(role = Role.Button, onClickLabel = back, onClick = onOpen).heightIn(min = 48.dp).padding(horizontal = Space.screen, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Glyph(Glyphs.Call, Modifier.size(20.dp), White)
        Text(name(line), Modifier.weight(1f), color = White, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            CallTexts.status(line)?.let { stringResource(it) } ?: CallTexts.time(nowMs - (line.call.connectedAtMs ?: nowMs)), Modifier.clearAndSetSemantics { }, color = White, style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** Icons that only calls need, in the manner of [Glyphs]. */
internal object CallGlyphs {
    val HangUp = glyph("hang up", "M4 15.5C3.4 14.9 3.4 13.9 3.9 13.2C5.8 10.8 8.8 9.5 12 9.5S18.2 10.8 20.1 13.2C20.6 13.9 20.6 14.9 20 15.5L18.6 16.6C18 17.1 17.1 17 16.6 16.4L15.1 14.4V12.6C13.1 12 10.9 12 8.9 12.6V14.4L7.4 16.4C6.9 17 6 17.1 5.4 16.6Z")
    val Pause = glyph("pause", "M9 6V18M15 6V18")
    val Swap = glyph("swap", "M7 4.5V19M7 19L3.8 15.8M7 19L10.2 15.8M17 19.5V5M17 5L13.8 8.2M17 5L20.2 8.2")
    val Speaker = glyph("speaker", "M4.5 9.8V14.2H7.5L12 18V6L7.5 9.8ZM15 9.5C16.4 10.9 16.4 13.1 15 14.5M17.5 7C20.2 9.8 20.2 14.2 17.5 17")
    val Microphone = glyph("microphone off", "M9.5 10V6.5C9.5 5.1 10.6 4 12 4S14.5 5.1 14.5 6.5V11.5M14.2 13.2C13.7 14 12.9 14.5 12 14.5C10.6 14.5 9.5 13.4 9.5 12M6.5 11.5C6.5 14.8 8.9 17 12 17C13.5 17 14.8 16.5 15.8 15.6M17.5 11.5C17.5 12 17.4 12.5 17.3 13M12 17V20M4.5 4.5L19.5 19.5")

    private fun glyph(name: String, data: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(data), stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
}
