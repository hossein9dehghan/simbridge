package dev.simbridge.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.simbridge.R
import dev.simbridge.ui.theme.Sim
import dev.simbridge.ui.theme.displayStyle

internal object Space {
    val screen = 20.dp
    /** Wide screens keep a readable column. */
    val column = 560.dp
}

/** Large text: rows become columns instead of getting squeezed. */
internal val largeText: Boolean
    @Composable get() = LocalDensity.current.fontScale >= 1.45f

/** Small drawings with words in them keep their size; the same words stand beside them in full size. */
@Composable
internal fun FixedText(maxScale: Float = 1f, content: @Composable () -> Unit) {
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density, minOf(d.fontScale, maxScale)), content = content)
}

/** In the digits of the app's language. */
@Composable
internal fun numeral(n: Int): String = String.format(LocalConfiguration.current.locales[0], "%d", n)

/** A whole page: edge to edge, scrolls, an optional back button, a large title. */
@Composable
internal fun Page(
    title: String?,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    bottom: (@Composable ColumnScope.() -> Unit)? = null,
    ambient: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Sim.colors
    val ground = if (ambient) {
        Brush.verticalGradient(0f to if (colors.dark) Color(0xFF1B1B1B) else Color(0xFFD9D9D9), 0.55f to colors.background)
    } else {
        Brush.verticalGradient(listOf(colors.background, colors.background))
    }
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    val sides = PaddingValues(start = insets.calculateStartPadding(direction), end = insets.calculateEndPadding(direction))
    Column(modifier.fillMaxSize().background(ground).padding(sides)) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = insets.calculateTopPadding()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = Space.column).fillMaxWidth().padding(horizontal = Space.screen)) {
                if (onBack != null) BackButton(onBack)
                if (title != null) {
                    Title(title, Modifier.padding(top = if (onBack == null) 24.dp else 18.dp, bottom = 16.dp))
                }
                content()
                Spacer(Modifier.height(32.dp + if (bottom == null) insets.calculateBottomPadding() else 0.dp))
            }
        }
        if (bottom != null) {
            Column(
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = Space.column).fillMaxWidth()
                    .padding(horizontal = Space.screen).padding(top = 8.dp, bottom = 16.dp + insets.calculateBottomPadding()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = bottom,
            )
        }
    }
}

@Composable
internal fun BackButton(onBack: () -> Unit) {
    val label = stringResource(R.string.back)
    IconButton(onBack, Modifier.padding(top = 8.dp).size(48.dp).clip(CircleShape).background(Sim.colors.surface).border(HairLine, Sim.colors.stroke, CircleShape)) {
        Icon(Glyphs.Back, label, Modifier.size(22.dp), Sim.colors.text)
    }
}

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier, large: Boolean = true) =
    Text(text, modifier.semantics { heading() }, Sim.colors.text, style = displayStyle(if (large) 32.sp else 24.sp))

@Composable
internal fun SectionTitle(text: String) = Text(
    text,
    Modifier.padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 10.dp).semantics { heading() },
    Sim.colors.text,
    style = MaterialTheme.typography.titleSmall,
)

@Composable
internal fun Footnote(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(horizontal = 16.dp, vertical = 10.dp), Sim.colors.textTertiary, style = MaterialTheme.typography.bodySmall)

@Composable
internal fun Body(text: String, modifier: Modifier = Modifier, color: Color = Sim.colors.textSecondary) =
    Text(text, modifier, color, style = MaterialTheme.typography.bodyLarge)

/** Rows that belong together, on one sheet of paper. */
@Composable
internal fun Group(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = MaterialTheme.shapes.large
    Column(modifier.fillMaxWidth().clip(shape).background(Sim.colors.surface).border(HairLine, Sim.colors.stroke.copy(alpha = if (Sim.colors.dark) 0.6f else 0.5f), shape), content = content)
}

@Composable
internal fun RowDivider(inset: Dp = 66.dp) = HorizontalDivider(Modifier.padding(start = inset), HairLine, Sim.colors.stroke)

@Composable
internal fun IconTile(glyph: ImageVector, filled: Boolean = false, size: Dp = 36.dp) {
    val colors = Sim.colors
    Box(Modifier.size(size).background(if (filled) colors.ink else colors.surfaceMuted, RoundedCornerShape(size * 0.3f)), Alignment.Center) {
        Glyph(glyph, Modifier.size(size * 0.56f), if (filled) colors.onInk else colors.text)
    }
}

/** One row of a [Group]. With [onClick] it is a button that leads somewhere. */
@Composable
internal fun Entry(
    title: String,
    glyph: ImageVector? = null,
    value: String? = null,
    detail: String? = null,
    valueColor: Color = Sim.colors.textSecondary,
    attention: Boolean = false,
    chevron: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val stacked = largeText
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .semantics(mergeDescendants = true) {}
            .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (glyph != null) {
            IconTile(glyph, filled = attention)
            Spacer(Modifier.size(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, Modifier.padding(top = 2.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
            if (stacked && value != null) Text(value, Modifier.padding(top = 2.dp), valueColor, style = MaterialTheme.typography.bodyMedium)
        }
        if (!stacked && value != null) Text(value, Modifier.padding(start = 12.dp).widthIn(max = 170.dp), valueColor, textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium)
        if (onClick != null && chevron) Glyph(Glyphs.Chevron, Modifier.padding(start = 8.dp).size(18.dp), Sim.colors.textTertiary)
    }
}

@Composable
internal fun SwitchEntry(title: String, glyph: ImageVector, detail: String?, on: Boolean, onChange: (Boolean) -> Unit) {
    val colors = Sim.colors
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(glyph)
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = colors.text, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, Modifier.padding(top = 2.dp), colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(
            on, null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = colors.switchOn, checkedBorderColor = colors.switchOn,
                uncheckedThumbColor = colors.textTertiary, uncheckedTrackColor = colors.surfaceMuted, uncheckedBorderColor = colors.textTertiary,
            ),
        )
    }
}

@Composable
internal fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, danger: Boolean = false, onClick: () -> Unit) {
    val colors = Sim.colors
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 56.dp), enabled && !busy,
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (danger) colors.dangerFill else colors.ink, contentColor = if (danger) Color.White else colors.onInk,
            disabledContainerColor = colors.surfaceMuted, disabledContentColor = colors.textTertiary,
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
    ) {
        if (busy) {
            if (Sim.still) Glyph(Glyphs.Refresh, Modifier.size(18.dp)) else CircularProgressIndicator(Modifier.size(18.dp), colors.textTertiary, 2.dp)
            Spacer(Modifier.size(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun SecondaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = Sim.colors.text, onClick: () -> Unit) {
    val colors = Sim.colors
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 52.dp), enabled,
        shape = RoundedCornerShape(26.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.surfaceMuted, contentColor = color,
            disabledContainerColor = colors.surfaceMuted, disabledContentColor = colors.textTertiary,
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
    ) { Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center) }
}

/** A small button inside a row. */
@Composable
internal fun PillButton(text: String, primary: Boolean = true, label: String? = null, onClick: () -> Unit) {
    val colors = Sim.colors
    Button(
        onClick, Modifier.heightIn(min = 48.dp).then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
        shape = RoundedCornerShape(24.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (primary) colors.ink else colors.surfaceMuted, contentColor = if (primary) colors.onInk else colors.text),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
    ) { Text(text, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center) }
}

@Composable
internal fun PlainButton(text: String, modifier: Modifier = Modifier, color: Color = Sim.colors.text, inset: Dp = 12.dp, onClick: () -> Unit) =
    TextButton(onClick, modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = inset, vertical = 8.dp)) { Text(text, color = color, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center) }

/** Says what will happen before it happens. */
@Composable
internal fun Confirmation(title: String, text: String, confirm: String, danger: Boolean = false, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, Modifier.semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium) } },
        confirmButton = { PlainButton(confirm, color = if (danger) Sim.colors.danger else Sim.colors.text) { onDismiss(); onConfirm() } },
        dismissButton = { PlainButton(stringResource(R.string.cancel), color = Sim.colors.textSecondary, onClick = onDismiss) },
        containerColor = Sim.colors.surface,
        shape = MaterialTheme.shapes.extraLarge,
    )
}

/** Yes or no at a glance: a filled check, or an empty circle. Never color alone. */
@Composable
internal fun CheckMark(done: Boolean, size: Dp = 26.dp) {
    val colors = Sim.colors
    if (done) {
        Box(Modifier.size(size).background(colors.ink, CircleShape), Alignment.Center) { Glyph(Glyphs.Check, Modifier.size(size * 0.62f), colors.onInk) }
    } else {
        Box(Modifier.size(size).border(1.5.dp, colors.textTertiary, CircleShape))
    }
}

/** A placeholder while something is read. */
@Composable
internal fun Skeleton(modifier: Modifier) = Box(modifier.clip(RoundedCornerShape(6.dp)).background(Sim.colors.surfaceMuted))

@Composable
internal fun LoadingRow() {
    val label = stringResource(R.string.loading)
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp).clearAndSetSemantics { contentDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        Skeleton(Modifier.size(36.dp))
        Spacer(Modifier.size(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Skeleton(Modifier.size(130.dp, 14.dp))
            Skeleton(Modifier.size(190.dp, 12.dp))
        }
    }
}

/** Technical text: never mirrored, never translated. */
@Composable
internal fun Mono(text: String, modifier: Modifier = Modifier) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Text(
            text, modifier, Sim.colors.textSecondary,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, textDirection = TextDirection.Ltr, textAlign = TextAlign.Left),
        )
    }
}
