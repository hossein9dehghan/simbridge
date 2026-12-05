package dev.simbridge.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.ui.theme.Sim
import kotlin.math.roundToInt

/**
 * The signature: one line, carried between two phones. Solid is carried, dotted is looking (with a moving stretch), a gap
 * is lost. It moves only while something is on its way, and stands still when animations are off.
 */
internal enum class LineState { CARRIED, SEARCHING, IDLE, BROKEN }

/** From [a] to [b]. [travel] 0..1 is where the moving stretch is, null when still. */
internal fun DrawScope.carriedLine(state: LineState, color: Color, width: Float, a: Offset, b: Offset, travel: Float?) {
    fun at(t: Float) = Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
    val length = (b - a).getDistance()
    if (length <= 0f) return
    fun solid(from: Float, to: Float) = drawLine(color, at(from.coerceIn(0f, 1f)), at(to.coerceIn(0f, 1f)), width, StrokeCap.Round)
    when (state) {
        LineState.CARRIED -> solid(0f, 1f)
        LineState.BROKEN -> {
            solid(0f, 0.25f)
            solid(0.75f, 1f)
        }
        LineState.SEARCHING, LineState.IDLE -> {
            // At least four dots, so that even the small glyph reads as dotted and not as cut.
            val gaps = maxOf(3, (length / (width * 2.4f)).roundToInt())
            val tint = if (travel != null) color.copy(alpha = color.alpha * 0.5f) else color
            for (i in 0..gaps) drawCircle(tint, width / 2, at(i / gaps.toFloat()))
            if (travel != null) {
                val stretch = 0.28f
                val centre = -stretch / 2 + travel * (1 + stretch)
                val from = (centre - stretch / 2).coerceIn(0f, 1f)
                val to = (centre + stretch / 2).coerceIn(0f, 1f)
                if (to > from) solid(from, to)
            }
        }
    }
}

/** 0..1 and back, or null when everything stands still. */
@Composable
internal fun travel(moving: Boolean): Float? {
    if (!moving || Sim.still) return null
    val value by rememberInfiniteTransition(label = "line").animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Reverse), label = "travel",
    )
    return value * value * (3 - 2 * value)
}

@Composable
internal fun CarriedLine(state: LineState, modifier: Modifier = Modifier, color: Color = Sim.colors.text, thickness: Dp = 3.dp, vertical: Boolean = true) {
    val travel = travel(state == LineState.SEARCHING)
    Canvas(if (vertical) modifier.width(thickness) else modifier.height(thickness)) {
        val w = thickness.toPx()
        if (vertical) {
            carriedLine(state, color, w, Offset(size.width / 2, w / 2), Offset(size.width / 2, size.height - w / 2), travel)
        } else {
            val ends = Offset(w / 2, size.height / 2) to Offset(size.width - w / 2, size.height / 2)
            val (a, b) = if (layoutDirection == LayoutDirection.Rtl) ends.second to ends.first else ends
            carriedLine(state, color, w, a, b, travel)
        }
    }
}

/** SIM, line, iPhone in one glyph. Never mirrored. */
@Composable
internal fun LinkMark(state: LineState, height: Dp, color: Color = Sim.colors.text, lineColor: Color = color) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(height * 0.72f, height)) { drawPath(simCardPath(androidx.compose.ui.geometry.Rect(Offset.Zero, size)), color) }
            Spacer(Modifier.width(height * 0.16f))
            CarriedLine(state, Modifier.width(height * 0.94f), lineColor, height * 0.13f, vertical = false)
            Spacer(Modifier.width(height * 0.16f))
            Canvas(Modifier.size(height * 0.62f, height)) { phoneOutline(color) }
        }
    }
}
