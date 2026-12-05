package dev.simbridge.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * The iPhone app's color tokens (docs/design/README.md): ink, paper and neutral grays. The only hues mean something:
 * success, warning, danger.
 */
@Immutable
internal data class Palette(
    val dark: Boolean,
    /** Primary fills; [onInk] is what stands on them. */
    val ink: Color,
    val inkEnd: Color,
    val inkSoft: Color,
    val onInk: Color,
    val background: Color,
    val surface: Color,
    val surfaceMuted: Color,
    val stroke: Color,
    val text: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val switchOn: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val dangerFill: Color,
) {
    companion object {
        val Light = Palette(
            dark = false,
            ink = Color(0xFF0B0B0B), inkEnd = Color(0xFF2E2E2E), inkSoft = Color(0xFFECECEC), onInk = Color(0xFFFFFFFF),
            background = Color(0xFFF3F3F3), surface = Color(0xFFFFFFFF), surfaceMuted = Color(0xFFE9E9E9), stroke = Color(0xFFDEDEDE),
            text = Color(0xFF0B0B0B), textSecondary = Color(0xFF555555), textTertiary = Color(0xFF676767), switchOn = Color(0xFF0B0B0B),
            success = Color(0xFF0A7043), warning = Color(0xFF8A5200), danger = Color(0xFFC4222C), dangerFill = Color(0xFFCF2832),
        )
        val Dark = Palette(
            dark = true,
            ink = Color(0xFFFFFFFF), inkEnd = Color(0xFFDCDCDC), inkSoft = Color(0xFF242424), onInk = Color(0xFF0B0B0B),
            background = Color(0xFF000000), surface = Color(0xFF151515), surfaceMuted = Color(0xFF262626), stroke = Color(0xFF303030),
            text = Color(0xFFF7F7F7), textSecondary = Color(0xFFA6A6A6), textTertiary = Color(0xFF929292), switchOn = Color(0xFF8A8A8A),
            success = Color(0xFF43D17F), warning = Color(0xFFFFB648), danger = Color(0xFFFF6A66), dangerFill = Color(0xFFD33038),
        )
        val LightMoreContrast = Palette(
            dark = false,
            ink = Color(0xFF000000), inkEnd = Color(0xFF000000), inkSoft = Color(0xFFE0E0E0), onInk = Color(0xFFFFFFFF),
            background = Color(0xFFF3F3F3), surface = Color(0xFFFFFFFF), surfaceMuted = Color(0xFFDEDEDE), stroke = Color(0xFF8A8A8A),
            text = Color(0xFF000000), textSecondary = Color(0xFF383838), textTertiary = Color(0xFF454545), switchOn = Color(0xFF000000),
            success = Color(0xFF075530), warning = Color(0xFF663C00), danger = Color(0xFF9C1620), dangerFill = Color(0xFFA81A24),
        )
        val DarkMoreContrast = Palette(
            dark = true,
            ink = Color(0xFFFFFFFF), inkEnd = Color(0xFFFFFFFF), inkSoft = Color(0xFF333333), onInk = Color(0xFF000000),
            background = Color(0xFF000000), surface = Color(0xFF1C1C1C), surfaceMuted = Color(0xFF343434), stroke = Color(0xFF7C7C7C),
            text = Color(0xFFFFFFFF), textSecondary = Color(0xFFD0D0D0), textTertiary = Color(0xFFBDBDBD), switchOn = Color(0xFF767676),
            success = Color(0xFF6BE39D), warning = Color(0xFFFFCB7D), danger = Color(0xFFFF918D), dangerFill = Color(0xFFB8232C),
        )

        /** The card of this phone is ink in both modes, like the black phone it stands for. */
        val CardTop = Color(0xFF2C2C2C)
        val CardEnd = Color(0xFF111111)
        val OnCard = Color(0xFFFFFFFF)
        val OnCardSecondary = Color(0xFFB8B8B8)
        val CardDanger = Color(0xFFFF6A66)
        val CardSuccess = Color(0xFF43D17F)

        fun of(dark: Boolean, moreContrast: Boolean): Palette = when {
            dark -> if (moreContrast) DarkMoreContrast else Dark
            else -> if (moreContrast) LightMoreContrast else Light
        }
    }
}
