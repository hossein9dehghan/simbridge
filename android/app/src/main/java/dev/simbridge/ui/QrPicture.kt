package dev.simbridge.ui

/** A QR code as pixels, always dark on light. */
internal class QrPicture private constructor(val side: Int, val argb: IntArray) {
    companion object {
        const val DARK = 0xFF000000.toInt()
        const val LIGHT = 0xFFFFFFFF.toInt()

        /** At most [maxSide] pixels wide if that gives a pixel per module; modules are whole pixels, so it stays sharp. */
        fun pixels(qr: QrCode, maxSide: Int): QrPicture {
            val modules = qr.size + 2 * QrCode.QUIET_ZONE
            val scale = maxOf(1, maxSide / modules)
            val side = modules * scale
            val argb = IntArray(side * side) { i ->
                val x = i % side / scale - QrCode.QUIET_ZONE
                val y = i / side / scale - QrCode.QUIET_ZONE
                if (x in 0 until qr.size && y in 0 until qr.size && qr[x, y]) DARK else LIGHT
            }
            return QrPicture(side, argb)
        }
    }
}
