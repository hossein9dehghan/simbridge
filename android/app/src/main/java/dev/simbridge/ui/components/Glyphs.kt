package dev.simbridge.ui.components

import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Our own icons: one round stroke, like the line. */
internal object Glyphs {
    val Back = glyph("back", "M20 12H5M11 5.5L4.5 12L11 18.5", mirror = true)
    val Chevron = glyph("chevron", "M9.5 6L15.5 12L9.5 18", mirror = true)
    val Down = glyph("down", "M6 9.5L12 15.5L18 9.5")
    val Check = glyph("check", "M5 12.5L10 17.5L19.5 7")
    val Close = glyph("close", "M6 6L18 18M18 6L6 18")
    val Bluetooth = glyph("bluetooth", "M7 8L17 16L12 20.5V3.5L17 8L7 16")
    val Wifi = glyph("wifi", "M3 9.5C8 4.8 16 4.8 21 9.5M6.3 13C9.5 10.1 14.5 10.1 17.7 13M9.6 16.4C11 15.2 13 15.2 14.4 16.4M12 19.5V19.5")
    val Share = glyph("share", "M12 13.2V13.2M8.2 16.2C6.2 13.9 6.2 10.4 8.4 8.3C10.4 6.4 13.6 6.4 15.6 8.3C17.8 10.4 17.8 13.9 15.8 16.2M5.2 18.8C1.9 15 2 9.2 5.6 5.7C9.2 2.3 14.8 2.3 18.4 5.7C22 9.2 22.1 15 18.8 18.8")
    val Message = glyph("message", "M4.5 6.5C4.5 5.4 5.4 4.5 6.5 4.5H17.5C18.6 4.5 19.5 5.4 19.5 6.5V14C19.5 15.1 18.6 16 17.5 16H11L6.5 20V16C5.4 16 4.5 15.1 4.5 14Z")
    val Sim = glyph("sim", "M7.5 3.5H13.5L18.5 8.5V18.5C18.5 19.6 17.6 20.5 16.5 20.5H7.5C6.4 20.5 5.5 19.6 5.5 18.5V5.5C5.5 4.4 6.4 3.5 7.5 3.5ZM9 12.5H15M9 16.5H15M12 12.5V16.5")
    val Call = glyph(
        "call",
        "M8.2 4.5H5.8C5 4.5 4.4 5.1 4.5 5.9C5.2 13.1 10.9 18.8 18.1 19.5C18.9 19.6 19.5 19 19.5 18.2V15.8L15.3 14L13.4 16C11.1 14.8 9.2 12.9 8 10.6L10 8.7Z",
    )
    val Dial = glyph("dial", "M6 6V6M12 6V6M18 6V6M6 12V12M12 12V12M18 12V12M12 18V18", width = 3.2f)
    val Clock = glyph("clock", "M12 3.8A8.2 8.2 0 1 1 11.99 3.8ZM12 7.5V12L15 14.5")
    val Person = glyph("person", "M12 4.2A3.9 3.9 0 1 1 11.99 4.2ZM4.8 20C5.6 16.5 8.5 14.6 12 14.6S18.4 16.5 19.2 20")
    val Bell = glyph("bell", "M6 10.5C6 7 8.5 4.5 12 4.5S18 7 18 10.5C18 15 19.5 16.5 19.5 16.5H4.5C4.5 16.5 6 15 6 10.5ZM10 20C11.2 20.8 12.8 20.8 14 20")
    val Sound = glyph("sound", "M4 10.5V13.5M8 7V17M12 4V20M16 8V16M20 10.5V13.5")
    val Mute = glyph("mute", "M4 10.5V13.5M8 8.5V17M12 13V20M12 4V8M16 8V11.5M20 10.5V13.5M4.5 4.5L19.5 19.5")
    val Guide = glyph("guide", "M6 4.5V4.5M6 12V12M6 19.5V19.5M6 8V8.2M6 15.8V16M11 4.5H20M11 12H20M11 19.5H17")
    val Info = glyph("info", "M12 3.8A8.2 8.2 0 1 1 11.99 3.8ZM12 11.2V16M12 8V8")
    val Shield = glyph("shield", "M12 3.8L18.5 6.3V11.5C18.5 15.7 15.8 18.8 12 20.2C8.2 18.8 5.5 15.7 5.5 11.5V6.3ZM9.2 11.9L11.3 14L15 10")
    val Warning = glyph("warning", "M12 4.2L20.5 19.2H3.5ZM12 10V14M12 16.7V16.7")
    val Refresh = glyph("refresh", "M19.2 10.2C18.4 6.8 15.5 4.4 12 4.4C9 4.4 6.4 6.1 5.1 8.6M4.6 4.6V8.8H8.8M4.8 13.8C5.6 17.2 8.5 19.6 12 19.6C15 19.6 17.6 17.9 18.9 15.4M19.4 19.4V15.2H15.2")
    val Gear = glyph("gear", "M4 7.5H9M15 7.5H20M4 16.5H12M18 16.5H20M12 4.7A2.8 2.8 0 1 1 11.99 4.7ZM15 13.7A2.8 2.8 0 1 1 14.99 13.7Z")
    val Globe = glyph("globe", "M12 3.8A8.2 8.2 0 1 1 11.99 3.8ZM3.9 12H20.1M12 3.8C9.2 6.2 8.2 9 8.2 12S9.2 17.8 12 20.2C14.8 17.8 15.8 15 15.8 12S14.8 6.2 12 3.8Z")
    val Document = glyph("document", "M6.5 3.8H13.5L18 8.3V18.5C18 19.5 17.4 20.2 16.5 20.2H7.5C6.6 20.2 6 19.5 6 18.5V4.8M9 12H15M9 16H13")
    val Power = glyph("power", "M12 3.8V11.5M7.2 6.6C5.4 8 4.3 10.1 4.3 12.5C4.3 16.8 7.7 20.2 12 20.2S19.7 16.8 19.7 12.5C19.7 10.1 18.6 8 16.8 6.6")
    val Lock = glyph("lock", "M7 10.5H17C18.1 10.5 19 11.4 19 12.5V18C19 19.1 18.1 20 17 20H7C5.9 20 5 19.1 5 18V12.5C5 11.4 5.9 10.5 7 10.5ZM8 10.5V8C8 5.8 9.8 4 12 4S16 5.8 16 8V10.5")
    val Dialer = glyph("control", "M7 4V20M12 4V20M17 4V20M5 9H9M10 15H14M15 8H19")
    val Moon = glyph("moon", "M19.8 14.4A8.2 8.2 0 1 1 9.6 4.2A6.6 6.6 0 0 0 19.8 14.4Z")
    val Checkup = glyph("checkup", "M4 7L6 9L9.5 5.2M13 7.2H20M4 16L6 18L9.5 14.2M13 16.2H20")
    val Plus = glyph("plus", "M12 5V19M5 12H19")

    internal fun glyph(name: String, data: String, mirror: Boolean = false, width: Float = 1.9f): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirror)
            .addPath(addPathNodes(data), stroke = SolidColor(Color.Black), strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            .build()
}

/** Decoration: the words beside it say the same. */
@Composable
internal fun Glyph(glyph: ImageVector, modifier: Modifier = Modifier, color: Color = LocalContentColor.current) = Icon(glyph, null, modifier, color)
