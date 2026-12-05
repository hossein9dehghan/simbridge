package dev.simbridge.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.ui.theme.Sim

// The pages of Android's settings, drawn: gray bars for what does not matter, real words for what to tap.

/** A piece of a phone screen on a quiet stage. [label] is what TalkBack says. */
@Composable
private fun Stage(label: String, height: Dp = 212.dp, content: @Composable BoxScope.() -> Unit) {
    FixedText(1.15f) {
        Box(
            Modifier.fillMaxWidth().height(height).clip(MaterialTheme.shapes.large).background(Sim.colors.surfaceMuted)
                .clearAndSetSemantics { contentDescription = label }.clipToBounds(),
            Alignment.TopCenter,
            content = content,
        )
    }
}

@Composable
private fun Screen(content: @Composable ColumnScope.() -> Unit) {
    val colors = Sim.colors
    val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    Column(
        Modifier.padding(top = 18.dp).padding(horizontal = 26.dp).widthIn(max = 320.dp).fillMaxWidth().height(260.dp)
            .clip(shape).background(colors.surface).border(1.5.dp, colors.textTertiary.copy(alpha = 0.6f), shape).padding(horizontal = 14.dp),
        content = content,
    )
}

@Composable
private fun Bar(width: Dp, height: Dp = 8.dp) = Box(Modifier.size(width, height).background(Sim.colors.stroke, CircleShape))

@Composable
private fun ScreenTitle(text: String) =
    Text(text, Modifier.padding(top = 18.dp, bottom = 8.dp), Sim.colors.text, fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, style = MaterialTheme.typography.titleMedium)

@Composable
private fun QuietRow(first: Dp, second: Dp? = null) = Column(Modifier.fillMaxWidth().height(34.dp).padding(horizontal = 10.dp), Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
    Bar(first)
    if (second != null) Bar(second, 5.dp)
}

/** The row to tap. */
@Composable
private fun TargetRow(text: String, trailing: @Composable () -> Unit) {
    val colors = Sim.colors
    Row(
        Modifier.fillMaxWidth().height(48.dp).background(colors.ink, RoundedCornerShape(14.dp)).padding(start = 12.dp, end = 10.dp),
        Arrangement.SpaceBetween, Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f, fill = false), colors.onInk, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        trailing()
    }
}

/** Where the finger goes. */
@Composable
private fun Tap(times: String? = null) {
    val colors = Sim.colors
    Box(Modifier.size(34.dp), Alignment.Center) {
        Canvas(Modifier.size(34.dp)) {
            drawCircle(colors.onInk.copy(alpha = 0.22f))
            drawCircle(colors.onInk.copy(alpha = 0.9f), size.width * 0.34f)
        }
        if (times != null) Text(times, color = colors.ink, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun On() {
    val colors = Sim.colors
    Box(Modifier.size(40.dp, 24.dp).background(colors.onInk, CircleShape).padding(3.dp), Alignment.CenterEnd) {
        Box(Modifier.size(18.dp).background(colors.ink, CircleShape))
    }
}

@Composable
internal fun BuildNumberPicture() = Stage(stringResource(R.string.picture_build)) {
    Screen {
        ScreenTitle(stringResource(R.string.android_about_phone))
        QuietRow(110.dp, 70.dp)
        TargetRow(stringResource(R.string.android_build_number)) { Tap(stringResource(R.string.seven_times)) }
        QuietRow(140.dp, 88.dp)
        QuietRow(96.dp)
    }
}

@Composable
internal fun WirelessDebuggingPicture() = Stage(stringResource(R.string.picture_wireless)) {
    Screen {
        ScreenTitle(stringResource(R.string.android_developer_options))
        QuietRow(124.dp, 84.dp)
        TargetRow(stringResource(R.string.android_wireless_debugging)) { On() }
        QuietRow(150.dp, 96.dp)
        QuietRow(104.dp)
    }
}

/** Android's dialog with the code, and our notification over it. The code in the picture is dots: it is different every time. */
@Composable
internal fun CodePicture() = Stage(stringResource(R.string.picture_code), 264.dp) {
    val colors = Sim.colors
    Screen { QuietRow(1.dp) }
    Column(Modifier.padding(horizontal = 14.dp).widthIn(max = 340.dp).fillMaxWidth().padding(top = 32.dp), Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally) {
        Row(
            Modifier.fillMaxWidth().background(colors.ink, RoundedCornerShape(20.dp)).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("SimBridge", color = colors.onInk.copy(alpha = 0.75f), fontSize = 11.sp, lineHeight = 16.sp, style = MaterialTheme.typography.labelSmall)
                Text(stringResource(R.string.android_code_notification), color = colors.onInk, fontSize = 13.sp, lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            }
            Text(
                stringResource(R.string.android_enter_code), Modifier.padding(start = 8.dp).background(colors.onInk, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp),
                colors.ink, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, style = MaterialTheme.typography.labelMedium,
            )
        }
        Column(
            Modifier.padding(horizontal = 30.dp).fillMaxWidth().background(colors.surface, RoundedCornerShape(24.dp))
                .border(1.5.dp, colors.textTertiary.copy(alpha = 0.6f), RoundedCornerShape(24.dp)).padding(16.dp),
        ) {
            Text(stringResource(R.string.android_pair_dialog), color = colors.text, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.android_pair_code), Modifier.padding(top = 8.dp), colors.textSecondary, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(6.dp)) {
                repeat(6) {
                    Box(Modifier.size(26.dp, 32.dp).background(colors.surfaceMuted, RoundedCornerShape(8.dp)), Alignment.Center) {
                        Box(Modifier.size(8.dp).background(colors.text, CircleShape))
                    }
                }
            }
        }
    }
}

@Composable
internal fun BatteryLimitsPicture() = Stage(stringResource(R.string.picture_limits)) {
    Screen {
        ScreenTitle(stringResource(R.string.samsung_battery))
        QuietRow(132.dp, 84.dp)
        TargetRow(stringResource(R.string.samsung_limits)) { Tap() }
        QuietRow(110.dp, 72.dp)
        QuietRow(146.dp)
    }
}

/** Samsung's list with SimBridge in it, and the button that adds. */
@Composable
internal fun NeverSleepingPicture() = Stage(stringResource(R.string.picture_never_sleeping)) {
    val colors = Sim.colors
    Screen {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { ScreenTitle(stringResource(R.string.samsung_never_sleeping)) }
            Box(Modifier.padding(top = 10.dp).size(30.dp).border(1.5.dp, colors.text, CircleShape), Alignment.Center) { Glyph(Glyphs.Plus, Modifier.size(18.dp), colors.text) }
        }
        QuietRow(124.dp)
        TargetRow("SimBridge") { Glyph(Glyphs.Check, Modifier.size(22.dp), colors.onInk) }
        QuietRow(98.dp)
        QuietRow(140.dp)
    }
}

/** What the helper changes: the sound of the call reaches the line. */
@Composable
internal fun HelperPicture() = Stage(stringResource(R.string.picture_helper), 168.dp) {
    val colors = Sim.colors
    Row(Modifier.align(Alignment.Center).padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(66.dp, 112.dp).background(androidx.compose.ui.graphics.Color(0xFF151515), RoundedCornerShape(16.dp)).border(1.dp, colors.textTertiary.copy(alpha = 0.6f), RoundedCornerShape(16.dp)), Alignment.Center) {
            Glyph(Glyphs.Sound, Modifier.size(34.dp), androidx.compose.ui.graphics.Color.White)
        }
        CarriedLine(LineState.CARRIED, Modifier.padding(horizontal = 10.dp).width(86.dp), vertical = false)
        Box(Modifier.size(66.dp, 112.dp).background(androidx.compose.ui.graphics.Color.White, RoundedCornerShape(16.dp)).border(1.dp, colors.stroke, RoundedCornerShape(16.dp)), Alignment.Center) {
            Glyph(Glyphs.Sound, Modifier.size(34.dp), androidx.compose.ui.graphics.Color(0xFF0B0B0B))
        }
    }
}
