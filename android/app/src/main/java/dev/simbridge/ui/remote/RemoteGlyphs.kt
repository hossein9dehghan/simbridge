package dev.simbridge.ui.remote

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import dev.simbridge.ui.components.Glyphs

/** The second phone's icons, in the same round stroke. Filled ones say "this one". */
internal object RemoteGlyphs {
    val Search = Glyphs.glyph("search", "M10.5 4.2A6.3 6.3 0 1 1 10.49 4.2ZM15.3 15.3L20 20")
    val More = Glyphs.glyph("more", "M12 5.5V5.5M12 12V12M12 18.5V18.5", width = 3f)
    val Write = Glyphs.glyph("write", "M5 19H8.2L18.6 8.6C19.4 7.8 19.4 6.6 18.6 5.8L18.2 5.4C17.4 4.6 16.2 4.6 15.4 5.4L5 15.8ZM13.6 7.2L16.8 10.4")
    val Send = Glyphs.glyph("send", "M4.5 5L20 12L4.5 19L6.8 12ZM6.8 12H12.5", mirror = true)
    val Trash = Glyphs.glyph("trash", "M4.5 7H19.5M9.5 7V4.8H14.5V7M6.5 7L7.3 18.6C7.4 19.5 8.1 20.2 9 20.2H15C15.9 20.2 16.6 19.5 16.7 18.6L17.5 7M10.2 10.8V16.4M13.8 10.8V16.4")
    val Copy = Glyphs.glyph("copy", "M9.5 8.5H18C18.8 8.5 19.5 9.2 19.5 10V18.5C19.5 19.3 18.8 20 18 20H9.5C8.7 20 8 19.3 8 18.5V10C8 9.2 8.7 8.5 9.5 8.5ZM5 15.5C4.7 15.3 4.5 14.9 4.5 14.5V5.5C4.5 4.7 5.2 4 6 4H15C15.4 4 15.8 4.2 16 4.5")
    val Forward = Glyphs.glyph("forward", "M13 5.5L19.5 11.5L13 17.5V13.8C9 13.8 6.5 15 4.5 18.5C5 13 7.5 9.6 13 9.2Z", mirror = true)
    val Pin = Glyphs.glyph("pin", "M8.5 4H15.5L14.8 10L17.5 13V14.5H6.5V13L9.2 10ZM12 14.5V20.5")
    val BellOff = Glyphs.glyph("bell-off", "M8 5.9C9 5 10.4 4.5 12 4.5C15.5 4.5 18 7 18 10.5C18 12 18.2 13.2 18.4 14.1M6.2 8.8C6.1 9.3 6 9.9 6 10.5C6 15 4.5 16.5 4.5 16.5H16.5M10 20C11.2 20.8 12.8 20.8 14 20M4.5 4.5L19.5 19.5")
    val Unread = Glyphs.glyph("unread", "M13.2 4.5H6.5C5.4 4.5 4.5 5.4 4.5 6.5V20L8 16H17.5C18.6 16 19.5 15.1 19.5 14V10.5M18.6 5.4V5.4")
    val Block = Glyphs.glyph("block", "M12 3.8A8.2 8.2 0 1 1 11.99 3.8ZM6.2 6.2L17.8 17.8")
    val People = Glyphs.glyph("people", "M9.2 5A3.4 3.4 0 1 1 9.19 5ZM3 18.8C3.7 15.8 6.2 14.2 9.2 14.2S14.7 15.8 15.4 18.8M15.6 5.2C17.2 5.4 18.4 6.7 18.4 8.4S17.2 11.4 15.6 11.6M17.6 14.7C19.4 15.4 20.6 16.9 21 18.8")
    val Star = Glyphs.glyph("star", "M12 4L14.5 9.2L20.2 10L16.1 14L17.1 19.7L12 17L6.9 19.7L7.9 14L3.8 10L9.5 9.2Z")
    val StarFilled = filled("star-filled", "M12 4L14.5 9.2L20.2 10L16.1 14L17.1 19.7L12 17L6.9 19.7L7.9 14L3.8 10L9.5 9.2Z")
    val PersonFilled = filled("person-filled", "M12 4.5A3.8 3.8 0 1 1 11.99 4.5ZM5 19.5C5.4 16 8.2 14.2 12 14.2S18.6 16 19 19.5Z")
    val Mail = Glyphs.glyph("mail", "M5.5 5.5H18.5C19.6 5.5 20.5 6.4 20.5 7.5V16.5C20.5 17.6 19.6 18.5 18.5 18.5H5.5C4.4 18.5 3.5 17.6 3.5 16.5V7.5C3.5 6.4 4.4 5.5 5.5 5.5ZM4 7.5L12 13L20 7.5")
    val Picture = Glyphs.glyph("picture", "M5.5 4.5H18.5C19.6 4.5 20.5 5.4 20.5 6.5V17.5C20.5 18.6 19.6 19.5 18.5 19.5H5.5C4.4 19.5 3.5 18.6 3.5 17.5V6.5C3.5 5.4 4.4 4.5 5.5 4.5ZM4 16.5L9 11.5L13 15.5L15.5 13.2L20 17.2M15.8 8.7V8.7")
    val Download = Glyphs.glyph("download", "M12 4V15M7 10.5L12 15.5L17 10.5M5 19.5H19")
    val Backspace = Glyphs.glyph("backspace", "M9 5.5H19C19.8 5.5 20.5 6.2 20.5 7V17C20.5 17.8 19.8 18.5 19 18.5H9L3.5 12ZM11 9.2L16.5 14.8M16.5 9.2L11 14.8")
    val Out = Glyphs.glyph("out", "M6 18L18 6M9.5 6H18V14.5")
    val In = Glyphs.glyph("in", "M18 6L6 18M14.5 18H6V9.5")
    val Missed = Glyphs.glyph("missed", "M4 8.5L11 15.5L20 6.5M14.5 6.5H20V12M4 13.5V8.5H9")
    val Rejected = Glyphs.glyph("rejected", "M6 18L18 6M8 6L18 16")
    val Error = Glyphs.glyph("error", "M12 3.8A8.2 8.2 0 1 1 11.99 3.8ZM12 7.8V12.6M12 16V16")
    val Contacts = Glyphs.glyph("contacts", "M6.5 3.8H17.5C18.6 3.8 19.5 4.7 19.5 5.8V18.2C19.5 19.3 18.6 20.2 17.5 20.2H6.5C5.4 20.2 4.5 19.3 4.5 18.2V5.8C4.5 4.7 5.4 3.8 6.5 3.8ZM12 7.4A2.4 2.4 0 1 1 11.99 7.4ZM8 16.6C8.5 14.7 10.1 13.8 12 13.8S15.5 14.7 16 16.6")
    val Keypad = Glyphs.Dial

    private fun filled(name: String, data: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(data), fill = SolidColor(Color.Black)).build()
}
