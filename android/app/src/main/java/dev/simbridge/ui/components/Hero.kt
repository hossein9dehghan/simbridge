package dev.simbridge.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.Matrix
import dev.simbridge.ui.theme.Sim

/** The idea: a black phone with the SIM, a white phone that uses it, and the line from one to the other. */
@Composable
internal fun BridgeHero(modifier: Modifier, linked: Boolean = false) {
    val dark = Sim.colors.dark
    val moving = !linked && !Sim.still
    val progress = if (moving) {
        val value by rememberInfiniteTransition(label = "hero").animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "hero")
        value
    } else {
        0.55f
    }
    val measure = remember { PathMeasure() }
    Canvas(modifier) {
        // The drawing is as tall as the canvas and keeps its proportions; it is centred.
        val h = size.height
        val w = minOf(size.width, h * 1.05f)
        val left = (size.width - w) / 2
        val phone = Size(h * 0.392f, h * 0.8f)
        val radius = phone.width * 0.2f
        val black = Rect(Offset(left + w * 0.27f - phone.width / 2, h * 0.47f - phone.height / 2), phone)
        val white = Rect(Offset(left + w * 0.72f - phone.width / 2, h * 0.56f - phone.height / 2), phone)

        if (dark) {
            // Light behind the black phone, so that its outline reads on black.
            val centre = Offset(black.center.x, h * 0.42f)
            drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.3f), Color.Transparent), centre, h * 0.5f), h * 0.5f, centre)
        }
        rotate(-7f, black.center) { blackPhone(black, radius, dark) }
        rotate(6f, white.center) { whitePhone(white, radius) }

        val sim = Offset(black.left + phone.width * 0.38f, black.top + phone.height * 0.36f)
        val line = Path().apply {
            moveTo(sim.x, sim.y)
            cubicTo(sim.x + w * 0.01f, -h * 0.07f, white.center.x - w * 0.02f, -h * 0.1f, white.center.x + w * 0.03f, white.top + phone.height * 0.15f)
        }
        val whiteOutline = turned(roundRectPath(white, radius), 6f, white.center)
        val blackOutline = turned(roundRectPath(black, radius), -7f, black.center)
        val ink = Color(0xFF0B0B0B)
        // The line flips tone where it crosses the phone of its own color.
        if (dark) {
            clipPath(whiteOutline, androidx.compose.ui.graphics.ClipOp.Difference) { signal(line, measure, Color.White, progress, linked) }
            clipPath(whiteOutline) { signal(line, measure, ink, progress, linked) }
        } else {
            clipPath(blackOutline, androidx.compose.ui.graphics.ClipOp.Difference) { signal(line, measure, ink, progress, linked) }
            clipPath(whiteOutline) { signal(line, measure, ink, progress, linked) }
            clipPath(whiteOutline, androidx.compose.ui.graphics.ClipOp.Difference) { clipPath(blackOutline) { signal(line, measure, Color.White, progress, linked) } }
        }
    }
}

private fun turned(path: Path, degrees: Float, pivot: Offset): Path = path.apply {
    transform(
        Matrix().apply {
            translate(pivot.x, pivot.y)
            rotateZ(degrees)
            translate(-pivot.x, -pivot.y)
        },
    )
}

private fun DrawScope.blackPhone(rect: Rect, radius: Float, dark: Boolean) {
    val w = rect.width
    soft(rect, radius, 0.2f)
    drawRoundRect(
        Brush.linearGradient(listOf(Color(if (dark) 0xFF3D3D3D else 0xFF3A3A3A), Color(0xFF0D0D0D)), rect.topLeft, rect.bottomRight),
        rect.topLeft, rect.size, CornerRadius(radius),
    )
    val border = if (dark) maxOf(1.6f * density, w * 0.018f) else 1f * density
    drawRoundRect(
        Color.White.copy(alpha = if (dark) 0.7f else 0.3f), rect.topLeft + Offset(border / 2, border / 2),
        Size(rect.width - border, rect.height - border), CornerRadius(radius - border / 2), Stroke(border),
    )
    drawCircle(Color.Black, w * 0.035f, Offset(rect.center.x, rect.top + w * 0.105f))
    val card = Rect(Offset(rect.left + w * 0.2f, rect.top + rect.height * 0.36f), Size(w * 0.38f, w * 0.49f))
    drawPath(simCardPath(card), Brush.verticalGradient(listOf(Color.White, Color(0xFFC9C9C9)), card.top, card.bottom))
    chip(Rect(Offset(card.left + card.width * 0.2f, card.top + card.height * 0.32f), Size(card.width * 0.6f, card.height * 0.5f)))
}

/** The contacts of a SIM card. */
internal fun DrawScope.chip(rect: Rect, color: Color = Color.Black) {
    val stroke = Stroke(1.4f * density)
    drawRoundRect(color, rect.topLeft, rect.size, CornerRadius(rect.width * 0.18f), stroke)
    for (y in listOf(0.36f, 0.66f)) {
        val at = rect.top + rect.height * y
        drawLine(color, Offset(rect.left, at), Offset(rect.left + rect.width * 0.34f, at), stroke.width)
        drawLine(color, Offset(rect.left + rect.width * 0.66f, at), Offset(rect.right, at), stroke.width)
    }
    drawRoundRect(color, Offset(rect.left + rect.width * 0.34f, rect.top + rect.height * 0.24f), Size(rect.width * 0.32f, rect.height * 0.52f), CornerRadius(2f * density), stroke)
}

private fun DrawScope.whitePhone(rect: Rect, radius: Float) {
    val w = rect.width
    soft(rect, radius, 0.16f)
    drawRoundRect(Brush.linearGradient(listOf(Color.White, Color(0xFFE7E7E7)), rect.topLeft, rect.bottomRight), rect.topLeft, rect.size, CornerRadius(radius))
    drawRoundRect(Color.Black.copy(alpha = 0.12f), rect.topLeft, rect.size, CornerRadius(radius), Stroke(1f * density))
    drawRoundRect(Color.Black, Offset(rect.center.x - w * 0.14f, rect.top + w * 0.07f), Size(w * 0.28f, w * 0.08f), CornerRadius(w * 0.04f))
    drawCircle(Brush.verticalGradient(listOf(Color(0xFF4A4A4A), Color(0xFF171717)), rect.top + w * 0.28f, rect.top + w * 0.58f), w * 0.14f, Offset(rect.center.x, rect.top + w * 0.43f))
    drawRoundRect(Color.Black.copy(alpha = 0.16f), Offset(rect.center.x - w * 0.2f, rect.top + w * 0.64f), Size(w * 0.4f, w * 0.05f), CornerRadius(w * 0.03f))
    fun bubble(y: Float, width: Float, incoming: Boolean) = drawRoundRect(
        if (incoming) Color(0xFFD9D9D9) else Color(0xFF0E0E0E),
        Offset(if (incoming) rect.left + w * 0.1f else rect.right - w * 0.1f - w * width, rect.top + w * y), Size(w * width, w * 0.16f), CornerRadius(w * 0.08f),
    )
    bubble(1.12f, 0.5f, true)
    bubble(1.33f, 0.38f, true)
    bubble(1.54f, 0.56f, false)
    drawRoundRect(Color.Black.copy(alpha = 0.16f), Offset(rect.left + w * 0.1f, rect.top + w * 1.79f), Size(w * 0.8f, w * 0.14f), CornerRadius(w * 0.07f), Stroke(1f * density))
}

/** A soft shadow without a blur, which not every renderer has. */
private fun DrawScope.soft(rect: Rect, radius: Float, strength: Float) {
    val layers = 10
    for (i in layers downTo 1) {
        val spread = i * rect.width * 0.011f
        drawRoundRect(
            Color.Black.copy(alpha = strength / layers * 0.36f), Offset(rect.left - spread, rect.top - spread + rect.width * 0.07f),
            Size(rect.width + 2 * spread, rect.height + 2 * spread), CornerRadius(radius + spread),
        )
    }
}

private fun DrawScope.signal(line: Path, measure: PathMeasure, color: Color, progress: Float, linked: Boolean) {
    val width = 2.6f * density
    measure.setPath(line, false)
    val length = measure.length
    fun dots(from: Float, to: Float) {
        val step = 8f * density
        var at = from * length
        while (at <= to * length) {
            drawCircle(color.copy(alpha = 0.55f), width / 2, measure.getPosition(at))
            at += step
        }
    }
    fun solid(from: Float, to: Float) {
        val part = Path()
        if (measure.getSegment(from * length, to * length, part, true)) drawPath(part, color, style = Stroke(3.6f * density, cap = StrokeCap.Round))
    }
    if (linked) return solid(0f, 1f)
    val tail = maxOf(0f, progress - 0.24f)
    if (tail > 0.03f) dots(0f, tail - 0.03f)
    dots(minOf(1f, progress + 0.03f), 1f)
    solid(tail, progress)
}
