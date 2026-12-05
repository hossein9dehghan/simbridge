package dev.simbridge.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.theme.Palette
import dev.simbridge.ui.theme.Sim
import dev.simbridge.ui.theme.displayStyle

/** This phone: ink in both modes, like the black phone it stands for. */
@Composable
internal fun DeviceCard(device: Facts.Device, onAllowSims: () -> Unit) {
    val shape = MaterialTheme.shapes.extraLarge
    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(Brush.linearGradient(listOf(Palette.CardTop, Palette.CardEnd)))
            .border(1.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.06f))), shape)
            .padding(20.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(stringResource(R.string.this_phone), color = Palette.OnCardSecondary, style = MaterialTheme.typography.bodySmall)
                Text(device.name, color = Palette.OnCard, style = displayStyle(22.sp))
            }
            device.battery?.let { Battery(it) }
        }
        HorizontalDivider(Modifier.padding(vertical = 16.dp), 1.dp, Color.White.copy(alpha = 0.14f))
        when (val sims = device.sims) {
            Facts.Sims.NotAllowed -> Text(
                stringResource(R.string.sims_not_allowed),
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(role = Role.Button, onClick = onAllowSims).heightIn(min = 48.dp).padding(vertical = 12.dp),
                Palette.OnCardSecondary,
                style = MaterialTheme.typography.bodyMedium,
            )
            is Facts.Sims.Known ->
                if (sims.list.isEmpty()) {
                    Text(stringResource(R.string.sims_none), color = Palette.OnCardSecondary, style = MaterialTheme.typography.bodyMedium)
                } else {
                    sims.list.forEachIndexed { i, sim ->
                        if (i > 0) Spacer(Modifier.height(16.dp))
                        SimRow(sim)
                    }
                }
        }
    }
}

@Composable
private fun SimRow(sim: Facts.Sim) {
    val name = sim.name.ifEmpty { stringResource(R.string.sim_slot, sim.slot) }
    val signal = sim.level?.let { pluralStringResource(R.plurals.signal_bars, it, it) }
    val label = listOfNotNull(stringResource(R.string.sim_slot, sim.slot), sim.name.ifEmpty { null }, signal).joinToString(", ")
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        SimBadge(sim.slot)
        Text(name, Modifier.weight(1f).padding(start = 12.dp, end = 12.dp), Palette.OnCard, style = MaterialTheme.typography.titleMedium)
        if (sim.level != null) SignalBars(sim.level)
    }
}

@Composable
internal fun SimBadge(slot: Int, color: Color = Palette.OnCard, inside: Color = Palette.CardEnd) {
    val solid = slot == 1
    Box(Modifier.size(19.dp, 25.dp), Alignment.Center) {
        Canvas(Modifier.size(19.dp, 25.dp)) { simBadge(color, solid) }
        FixedText {
            Text(
                numeral(slot), Modifier.padding(top = 2.dp), if (solid) inside else color,
                fontSize = 12.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold,
            )
        }
    }
}

/** Status glyphs are not mirrored. */
@Composable
private fun SignalBars(level: Int) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Canvas(Modifier.size(22.dp, 15.dp)) {
            val bar = size.width / 5.4f
            for (i in 0..3) {
                val h = size.height * (0.34f + 0.22f * i)
                drawRoundRect(Color.White.copy(alpha = if (i < level) 1f else 0.26f), Offset(i * bar * 1.46f, size.height - h), Size(bar, h), CornerRadius(bar * 0.3f))
            }
        }
    }
}

@Composable
private fun Battery(battery: Facts.Battery) {
    val label = stringResource(if (battery.charging) R.string.battery_charging else R.string.battery, battery.percent)
    val percent = stringResource(R.string.percent, battery.percent)
    Column(Modifier.clearAndSetSemantics { contentDescription = label }, horizontalAlignment = Alignment.End) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Canvas(Modifier.size(34.dp, 16.dp)) {
                val body = Size(size.width - 4.dp.toPx(), size.height)
                drawRoundRect(Color.White.copy(alpha = 0.55f), size = body, cornerRadius = CornerRadius(5.dp.toPx()), style = Stroke(1.2.dp.toPx()))
                drawRoundRect(Color.White.copy(alpha = 0.55f), Offset(body.width + 1.5.dp.toPx(), size.height * 0.32f), Size(2.dp.toPx(), size.height * 0.36f), CornerRadius(1.dp.toPx()))
                val gap = 2.6.dp.toPx()
                val fill = if (battery.charging) Palette.CardSuccess else if (battery.percent <= 20) Palette.CardDanger else Color.White
                val w = (body.width - 2 * gap) * battery.percent / 100f
                drawRoundRect(fill, Offset(gap, gap), Size(maxOf(w, 2.dp.toPx()), body.height - 2 * gap), CornerRadius(2.6.dp.toPx()))
            }
        }
        Text(percent, Modifier.padding(top = 4.dp), Palette.OnCardSecondary, style = MaterialTheme.typography.bodySmall)
    }
}

/** The line between two cards, with its meaning beside it. With large text the words go above the next card instead. */
@Composable
internal fun Stem(state: LineState, label: String?, color: Color = Sim.colors.text) {
    if (largeText) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            CarriedLine(state, Modifier.padding(vertical = 6.dp).height(44.dp), color)
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            CarriedLine(state, Modifier.height(56.dp), color)
            Box(Modifier.weight(1f).padding(start = 14.dp)) {
                if (label != null) Text(label, color = if (state == LineState.CARRIED) Sim.colors.textSecondary else Sim.colors.text, style = MaterialTheme.typography.labelMedium.copy(lineBreak = LineBreak.Heading))
            }
        }
    }
}

/** An iPhone: the paper counterpart of [DeviceCard]. */
@Composable
internal fun PaperCard(title: String, detail: String, onClick: () -> Unit) {
    val shape = MaterialTheme.shapes.extraLarge
    Row(
        Modifier.fillMaxWidth().clip(shape).background(Sim.colors.surface).border(HairLine, Sim.colors.stroke, shape)
            .clickable(role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) {}.padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PhoneOutline(44.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Sim.colors.text, style = MaterialTheme.typography.titleMedium)
            Text(detail, Modifier.padding(top = 2.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        Glyph(Glyphs.Chevron, Modifier.padding(start = 8.dp).size(18.dp), Sim.colors.textTertiary)
    }
}
