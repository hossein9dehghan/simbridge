package dev.simbridge.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.ui.theme.Sim
import kotlin.math.tan

/** A SIM card: rounded, the top right corner cut. Never mirrored, like the real card. */
internal fun simCardPath(rect: Rect, radius: Float = minOf(rect.width, rect.height) * 0.2f, cut: Float = minOf(rect.width, rect.height) * 0.36f) =
    Path().apply {
        val soft = radius * 0.5f * tan(Math.toRadians(22.5)).toFloat()
        val diagonal = soft * 0.7071f
        moveTo(rect.left + radius, rect.top)
        lineTo(rect.right - cut - soft, rect.top)
        quadraticTo(rect.right - cut, rect.top, rect.right - cut + diagonal, rect.top + diagonal)
        lineTo(rect.right - diagonal, rect.top + cut - diagonal)
        quadraticTo(rect.right, rect.top + cut, rect.right, rect.top + cut + soft)
        lineTo(rect.right, rect.bottom - radius)
        arcTo(Rect(rect.right - 2 * radius, rect.bottom - 2 * radius, rect.right, rect.bottom), 0f, 90f, false)
        lineTo(rect.left + radius, rect.bottom)
        arcTo(Rect(rect.left, rect.bottom - 2 * radius, rect.left + 2 * radius, rect.bottom), 90f, 90f, false)
        lineTo(rect.left, rect.top + radius)
        arcTo(Rect(rect.left, rect.top, rect.left + 2 * radius, rect.top + 2 * radius), 180f, 90f, false)
        close()
    }

internal object SimCardShape : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Generic(simCardPath(Rect(Offset.Zero, size)))
}

/** The far end of the line: the iPhone as an outline. */
internal fun DrawScope.phoneOutline(color: Color, rect: Rect = Rect(Offset.Zero, size)) {
    val width = maxOf(1.5f * density, rect.height * 0.055f)
    val inner = rect.deflate(width / 2)
    drawRoundRect(color, inner.topLeft, inner.size, CornerRadius(rect.height * 0.15f), Stroke(width))
    val island = Size(rect.height * 0.16f, maxOf(2f * density, rect.height * 0.055f))
    drawRoundRect(color, Offset(rect.center.x - island.width / 2, rect.top + rect.height * 0.12f), island, CornerRadius(island.height))
}

@Composable
internal fun PhoneOutline(height: Dp, color: Color = Sim.colors.text) {
    Canvas(Modifier.size(height * 0.54f, height)) { phoneOutline(color) }
}

/** Placeholder mark until U-01: two SIM cards, one seen through the other, on an ink tile. */
@Composable
internal fun BrandMark(size: Dp) {
    val colors = Sim.colors
    Canvas(Modifier.size(size)) {
        drawRoundRect(
            Brush.linearGradient(listOf(colors.inkEnd, colors.ink), Offset.Zero, Offset(this.size.width, this.size.height)),
            cornerRadius = CornerRadius(this.size.width * 0.26f),
        )
        val side = this.size.width * 0.56f
        val o = this.size.width * 0.22f
        val card = Size(side * 0.62f, side * 0.76f)
        val glyph = Path().apply {
            fillType = PathFillType.EvenOdd
            addPath(simCardPath(Rect(Offset(o, o), card)))
            addPath(simCardPath(Rect(Offset(o + side - card.width, o + side - card.height), card)))
        }
        drawPath(glyph, colors.onInk)
    }
}

/** SIM 1 is solid, SIM 2 is outlined; the number inside is drawn by the caller. */
internal fun DrawScope.simBadge(color: Color, solid: Boolean) {
    val width = 1.6f * density
    if (solid) {
        drawPath(simCardPath(Rect(Offset.Zero, size)), color)
    } else {
        drawPath(simCardPath(Rect(Offset.Zero, size).deflate(width / 2)), color, style = Stroke(width))
    }
}

internal fun roundRectPath(rect: Rect, radius: Float) = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(radius))) }

internal val HairLine = 1.dp
