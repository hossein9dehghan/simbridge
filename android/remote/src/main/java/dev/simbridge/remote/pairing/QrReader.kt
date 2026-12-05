package dev.simbridge.remote.pairing

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** Finds a QR code in the brightness of a picture (ZXing). Not thread-safe. */
class QrReader {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true, DecodeHintType.CHARACTER_SET to "UTF-8")
    private var inverted = false

    /** [luma]: rows of [rowStride] bytes, of which [width] are the picture; the last one may be shorter. Null: no code. */
    fun read(luma: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        if (width < 21 || height < 21 || luma.size < rowStride * (height - 1) + width) return null
        // ZXing wants every row whole.
        val rows = if (luma.size >= rowStride * height) luma else luma.copyOf(rowStride * height)
        val source = PlanarYUVLuminanceSource(rows, rowStride, height, 0, 0, width, height, false)
        // Light on dark (a screen in dark mode with a code of its own) every second time: each look takes a few milliseconds.
        inverted = !inverted
        return look(source) ?: if (inverted) look(source.invert()) else null
    }

    private fun look(source: LuminanceSource): String? = try {
        reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
    } catch (_: ReaderException) {
        null
    } finally {
        reader.reset()
    }
}
