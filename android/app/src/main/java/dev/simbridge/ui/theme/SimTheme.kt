package dev.simbridge.ui.theme

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.simbridge.R

internal val LocalPalette = staticCompositionLocalOf { Palette.Light }

/** Everything stands still: animations are off on this phone, or a picture of the screen is being taken. */
internal val LocalStill = staticCompositionLocalOf { false }

internal object Sim {
    val colors: Palette
        @Composable @ReadOnlyComposable get() = LocalPalette.current
    val still: Boolean
        @Composable @ReadOnlyComposable get() = LocalStill.current
}

/** Titles; the voice of the app. Latin is drawn wider than the system font is, like the expanded cut on the iPhone. */
@Composable
@ReadOnlyComposable
internal fun displayStyle(size: TextUnit, lineHeight: TextUnit = 1.16.em): TextStyle {
    val base = MaterialTheme.typography.displaySmall
    return base.copy(fontSize = size, lineHeight = if (base.textGeometricTransform == null) 1.4.em else lineHeight)
}

private val vazirmatn = FontFamily(
    Font(R.font.vazirmatn_regular, FontWeight.Normal),
    Font(R.font.vazirmatn_semibold, FontWeight.SemiBold),
    Font(R.font.vazirmatn_bold, FontWeight.Bold),
)

/** Vazirmatn has no Latin letters (the "non-Latin" cut), so these come from the system font. */
private fun typography(persian: Boolean): Typography {
    val family = if (persian) vazirmatn else FontFamily.Default
    // Vazirmatn is taller; the same line height would cut its dots off.
    val leading = if (persian) 1.16f else 1f
    fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
        TextStyle(fontFamily = family, fontSize = size.sp, lineHeight = (line * leading).sp, fontWeight = weight, lineBreak = LineBreak.Paragraph)
    val heading = style(34, 40, FontWeight.Bold).copy(
        lineBreak = LineBreak.Heading,
        letterSpacing = if (persian) TextUnit.Unspecified else (-0.02).em,
        textGeometricTransform = if (persian) null else TextGeometricTransform(scaleX = 1.14f),
    )
    return Typography(
        displayLarge = heading, displayMedium = heading, displaySmall = heading,
        headlineLarge = heading, headlineMedium = heading, headlineSmall = heading.copy(fontSize = 22.sp, lineHeight = (28 * leading).sp),
        titleLarge = style(20, 26, FontWeight.SemiBold), titleMedium = style(17, 23, FontWeight.SemiBold), titleSmall = style(15, 20, FontWeight.SemiBold),
        bodyLarge = style(17, 24), bodyMedium = style(15, 21), bodySmall = style(13, 18),
        labelLarge = style(16, 22, FontWeight.SemiBold), labelMedium = style(13, 18, FontWeight.SemiBold), labelSmall = style(12, 16, FontWeight.SemiBold),
    )
}

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp), extraLarge = RoundedCornerShape(28.dp),
)

private fun scheme(p: Palette) = (if (p.dark) darkColorScheme() else lightColorScheme()).copy(
    primary = p.ink, onPrimary = p.onInk, primaryContainer = p.inkSoft, onPrimaryContainer = p.text,
    secondary = p.ink, onSecondary = p.onInk, secondaryContainer = p.surfaceMuted, onSecondaryContainer = p.text,
    tertiary = p.ink, onTertiary = p.onInk, tertiaryContainer = p.inkSoft, onTertiaryContainer = p.text,
    background = p.background, onBackground = p.text, surface = p.background, onSurface = p.text,
    surfaceVariant = p.surfaceMuted, onSurfaceVariant = p.textSecondary, surfaceTint = p.background,
    surfaceBright = p.surface, surfaceDim = p.background, surfaceContainerLowest = p.background, surfaceContainerLow = p.surface,
    surfaceContainer = p.surface, surfaceContainerHigh = p.surface, surfaceContainerHighest = p.surfaceMuted,
    inverseSurface = p.ink, inverseOnSurface = p.onInk, inversePrimary = p.onInk,
    outline = p.stroke, outlineVariant = p.stroke,
    error = p.danger, onError = p.onInk, errorContainer = p.inkSoft, onErrorContainer = p.danger,
)

@Composable
internal fun SimTheme(
    dark: Boolean = isSystemInDarkTheme(),
    moreContrast: Boolean = systemMoreContrast(),
    still: Boolean = systemStill(),
    content: @Composable () -> Unit,
) {
    val persian = LocalConfiguration.current.locales[0].language == "fa"
    val palette = remember(dark, moreContrast) { Palette.of(dark, moreContrast) }
    val type = remember(persian) { typography(persian) }
    CompositionLocalProvider(LocalPalette provides palette, LocalStill provides still) {
        MaterialTheme(remember(palette) { scheme(palette) }, shapes, type) {
            CompositionLocalProvider(LocalContentColor provides palette.text, content = content)
        }
    }
}

@Composable
internal fun systemMoreContrast(): Boolean {
    val context = LocalContext.current
    return remember(LocalConfiguration.current) {
        Build.VERSION.SDK_INT >= 34 && (context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).contrast >= 0.5f
    }
}

@Composable
internal fun systemStill(): Boolean {
    val context = LocalContext.current
    return remember(LocalConfiguration.current) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}
