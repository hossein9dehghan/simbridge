package dev.simbridge.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** WCAG contrast of what stands on what, in all four palettes. */
class ContrastTest {
    private val palettes = mapOf(
        "light" to Palette.Light, "dark" to Palette.Dark, "light, more contrast" to Palette.LightMoreContrast, "dark, more contrast" to Palette.DarkMoreContrast,
    )

    @Test
    fun `text is readable`() {
        for ((name, p) in palettes) {
            for (ground in listOf(p.background, p.surface, p.surfaceMuted, p.inkSoft)) {
                check("$name text", p.text, ground, 7.0)
                check("$name secondary", p.textSecondary, ground, 4.5)
                check("$name tertiary", p.textTertiary, ground, 4.5)
            }
            for (ground in listOf(p.background, p.surface)) for (hue in listOf(p.success, p.warning, p.danger)) check("$name hue", hue, ground, 4.5)
            check("$name secondary button, danger", p.danger, p.surface, 4.5)
            check("$name primary button", p.onInk, p.ink, 7.0)
            check("$name primary button, end", p.onInk, p.inkEnd, 7.0)
            check("$name danger button", Color.White, p.dangerFill, 4.5)
            check("$name disabled button", p.textTertiary, p.surfaceMuted, 4.5)
            check("$name notification in the picture", p.onInk.copy(alpha = 0.75f).compositeOver(p.ink), p.ink, 4.5)
        }
        for (ground in listOf(Palette.CardTop, Palette.CardEnd)) {
            check("card", Palette.OnCard, ground, 7.0)
            check("card secondary", Palette.OnCardSecondary, ground, 4.5)
        }
    }

    @Test
    fun `what is not text can be seen`() {
        for ((name, p) in palettes) {
            check("$name switch track", p.switchOn, p.surface, 3.0)
            check("$name switch knob", Color.White, p.switchOn, 3.0)
            check("$name switch off", p.textTertiary, p.surfaceMuted, 3.0)
            check("$name empty check", p.textTertiary, p.surface, 3.0)
            check("$name idle line", p.textTertiary, p.background, 3.0)
            check("$name lost line", p.danger, p.background, 3.0)
        }
        for (ground in listOf(Palette.CardTop, Palette.CardEnd)) for (c in listOf(Palette.CardDanger, Palette.CardSuccess)) check("card gauge", c, ground, 3.0)
    }

    @Test
    fun `grays have no tint`() {
        for (p in palettes.values) {
            for (c in listOf(p.ink, p.inkEnd, p.inkSoft, p.onInk, p.background, p.surface, p.surfaceMuted, p.stroke, p.text, p.textSecondary, p.textTertiary, p.switchOn)) {
                assertEquals(c.red, c.green, 0f)
                assertEquals(c.green, c.blue, 0f)
            }
        }
    }

    private fun check(name: String, a: Color, b: Color, least: Double) {
        val (light, dark) = listOf(luminance(a), luminance(b)).sortedDescending()
        val ratio = (light + 0.05) / (dark + 0.05)
        println("contrast %-40s %5.2f (least %.1f)".format(name, ratio, least))
        assertTrue("$name: $ratio < $least", ratio >= least)
    }

    private fun luminance(c: Color): Double = listOf(c.red, c.green, c.blue).map { it.toDouble() }
        .map { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }.let { (r, g, b) -> 0.2126 * r + 0.7152 * g + 0.0722 * b }
}
