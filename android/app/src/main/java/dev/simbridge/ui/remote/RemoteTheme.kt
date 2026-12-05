package dev.simbridge.ui.remote

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import dev.simbridge.ui.theme.Palette
import dev.simbridge.ui.theme.Sim
import dev.simbridge.ui.theme.SimTheme
import dev.simbridge.ui.theme.systemMoreContrast
import dev.simbridge.ui.theme.systemStill

/** The second phone's screens: the same black and white, in Android's own shapes and type (the system font), because they stand in for its messages and phone apps. */
@Composable
internal fun RemoteTheme(dark: Boolean = isSystemInDarkTheme(), moreContrast: Boolean = systemMoreContrast(), still: Boolean = systemStill(), content: @Composable () -> Unit) {
    SimTheme(dark, moreContrast, still) {
        val p = Sim.colors
        val sheet = sheet(p)
        val scheme = MaterialTheme.colorScheme
        val colors = remember(p) {
            scheme.copy(
                background = sheet, surface = sheet, surfaceBright = sheet, surfaceDim = sheet, surfaceContainerLowest = sheet, surfaceTint = sheet,
                surfaceContainerLow = p.surface, surfaceContainer = raised(p), surfaceContainerHigh = p.surface, surfaceContainerHighest = p.surfaceMuted,
                secondaryContainer = p.surfaceMuted, onSecondaryContainer = p.text, outline = p.textTertiary, outlineVariant = p.stroke,
            )
        }
        MaterialTheme(colors, MaterialTheme.shapes, remember { type() }, content)
    }
}

/** Lists and conversations stand on plain paper. */
private fun sheet(p: Palette): Color = if (p.dark) p.background else p.surface

/** What lies over it: the bar with the tabs. */
private fun raised(p: Palette): Color = if (p.dark) p.surface else p.background

/** Android's own sizes. Persian letters are taller than the line: it grows with them instead of cutting them off. */
private fun type(): Typography {
    fun TextStyle.tall() = copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
    return Typography().run {
        copy(
            displayLarge.tall(), displayMedium.tall(), displaySmall.tall(), headlineLarge.tall(), headlineMedium.tall(), headlineSmall.tall(), titleLarge.tall(), titleMedium.tall(),
            titleSmall.tall(), bodyLarge.tall(), bodyMedium.tall(), bodySmall.tall(), labelLarge.tall(), labelMedium.tall(), labelSmall.tall(),
        )
    }
}
