package dev.simbridge.ui

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.PairUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.random.Random

/** Our encoder against ZXing (tests only): module by module, and read back from a picture. */
class QrCodeTest {
    private fun text(length: Int, random: Random) = String(CharArray(length) { (0x21 + random.nextInt(0x5e)).toChar() })
        .let { if (it.isEmpty()) it else "a" + it.drop(1) } // a lower-case letter: ZXing uses byte mode

    private fun assertSameAsZxing(text: String, mask: Int) {
        val expected = Encoder.encode(text, ErrorCorrectionLevel.M, mapOf(EncodeHintType.QR_MASK_PATTERN to mask))
        val ours = QrCode.encode(text.toByteArray(), mask)
        val what = "length ${text.length}, mask $mask"
        assertEquals(what, expected.version.versionNumber, ours.version)
        assertEquals(what, expected.matrix.width, ours.size)
        for (y in 0 until ours.size) for (x in 0 until ours.size) {
            assertEquals("$what, module $x,$y", expected.matrix.get(x, y).toInt() == 1, ours[x, y])
        }
    }

    @Test
    fun `every length, with changing masks, is the same as ZXing's`() {
        val random = Random(1)
        for (length in 1..MAX) assertSameAsZxing(text(length, random), length % 8)
    }

    @Test
    fun `every mask in every version is the same as ZXing's`() {
        val random = Random(2)
        for (length in listOf(14, 26, 42, 62, 84, 106, 122, 152, 180, 213, 251, 287)) for (mask in 0..7) assertSameAsZxing(text(length, random), mask)
    }

    @Test
    fun `the limit of every version`() {
        listOf(14, 26, 42, 62, 84, 106, 122, 152, 180, 213, 251, 287).forEachIndexed { i, length ->
            assertEquals(i + 1, QrCode.encode(ByteArray(length)).version)
            if (i < 11) assertEquals(i + 2, QrCode.encode(ByteArray(length + 1)).version)
        }
        assertThrows(IllegalArgumentException::class.java) { QrCode.encode(ByteArray(MAX + 1)) }
        assertThrows(IllegalArgumentException::class.java) { QrCode.encode(ByteArray(1), 8) }
    }

    /** The four rules of the standard, worked out by hand. */
    @Test
    fun `the penalty decides between masks`() {
        fun line(text: String) = QrCode.linePenalty(BooleanArray(text.length) { text[it] == '#' })
        assertEquals(0, line("####.####."))
        assertEquals(3, line("#####."))
        assertEquals(5, line("#######."))
        assertEquals(6, line("#####....."))
        assertEquals(40, line("#.###.#...."))
        assertEquals(40, line("....#.###.#"))
        assertEquals(80, line("....#.###.#...."))
        assertEquals(0, line("#.###.#...#"))
        assertEquals("48 for runs, 75 for blocks, 100 for no dark module", 223, QrCode.penalty(Array(6) { BooleanArray(6) }))
        assertEquals(0, QrCode.penalty(Array(6) { y -> BooleanArray(6) { x -> (x + y) % 2 == 0 } }))
        // 13 of 36 modules are dark: two whole steps of 5 % away from half. The last column is a run of six.
        val uneven = Array(6) { y -> BooleanArray(6) { x -> (x + y) % 2 == 0 && x < 5 && !(x == 0 && y == 0) && !(x == 1 && y == 1) } }
        assertEquals(13, uneven.sumOf { row -> row.count { it } })
        val blocks = 3 * (0 until 5).sumOf { y -> (0 until 5).count { x -> listOf(uneven[y][x + 1], uneven[y + 1][x], uneven[y + 1][x + 1]).all { it == uneven[y][x] } } }
        assertEquals(blocks + 4 + 20, QrCode.penalty(uneven))
        // encode() picks the lowest one.
        val data = "simbridge".toByteArray()
        fun penalty(qr: QrCode) = QrCode.penalty(Array(qr.size) { y -> BooleanArray(qr.size) { x -> qr[x, y] } })
        assertEquals((0..7).minOf { penalty(QrCode.encode(data, it)) }, penalty(QrCode.encode(data)))
    }

    @Test
    fun `a pairing URL is read back from the picture`() {
        val random = java.security.SecureRandom()
        repeat(5) {
            val url = PairUrl(SoftwareKeyAgreement.generate().publicKey, random.generateSeed(16), random.generateSeed(16), 1_800_000_000).build()
            assertEquals("the same shape", url.length, urlLike(it).length)
            val qr = QrCode.encode(url.toByteArray())
            assertEquals(9, qr.version)
            assertEquals(url, read(qr))
        }
    }

    /** Eight of them mislead ZXing's search, see [read]. They are ZXing's own codes too, module by module. */
    @Test
    fun `a thousand URLs, always the same, are ZXing's codes and are read back`() {
        val misled = ArrayList<Int>()
        for (seed in 0 until 1000) {
            val url = urlLike(seed)
            val qr = QrCode.encode(url.toByteArray())
            assertEquals("seed $seed", url, read(qr))
            val mask = (0..7).single { same(QrCode.encode(url.toByteArray(), it), qr) }
            assertSameAsZxing(url, mask)
            if (search(qr) != url) misled += seed
        }
        assertEquals(listOf(84, 138, 205, 210, 350, 636, 692, 927), misled)
    }

    private fun same(a: QrCode, b: QrCode) = (0 until a.size).all { y -> (0 until a.size).all { x -> a[x, y] == b[x, y] } }

    /** As long as a pairing URL and of the same letters. Not a pairing: the key is no point of the curve. */
    private fun urlLike(seed: Int): String {
        val random = Random(seed)
        fun part(size: Int) = random.nextBytes(size).also { if (size == 65) it[0] = 4 }.let(java.util.Base64.getUrlEncoder().withoutPadding()::encodeToString)
        return "simbridge://pair?v=1&k=${part(65)}&id=${part(16)}&c=${part(16)}&e=1800000000"
    }

    /**
     * What the app draws: black on white, with the quiet zone. Read as what it is, an upright picture (PURE_BARCODE), not
     * looked for as in a photo. ZXing's search for the three corners stops at the first three spots that look like one,
     * and in about 1.3 % of all codes of this size, ZXing's own included, one of them lies in the data. It then says
     * "format", "checksum" or "not found", whichever comes first.
     */
    private fun read(qr: QrCode): String {
        val picture = QrPicture.pixels(qr, 300)
        return QRCodeReader().decode(bitmap(picture), mapOf(DecodeHintType.PURE_BARCODE to true)).text
    }

    private fun search(qr: QrCode): String? = try {
        QRCodeReader().decode(bitmap(QrPicture.pixels(qr, 300)), mapOf(DecodeHintType.TRY_HARDER to true)).text
    } catch (_: ReaderException) {
        null
    }

    private fun bitmap(picture: QrPicture): BinaryBitmap {
        val source = object : LuminanceSource(picture.side, picture.side) {
            override fun getRow(y: Int, row: ByteArray?): ByteArray = ByteArray(width) { picture.argb[y * width + it].toByte() }
            override fun getMatrix(): ByteArray = ByteArray(width * height) { picture.argb[it].toByte() }
        }
        return BinaryBitmap(HybridBinarizer(source))
    }

    @Test
    fun `the picture has whole modules, a quiet zone and fits`() {
        val qr = QrCode.encode("a".toByteArray())
        val p = QrPicture.pixels(qr, 300)
        assertEquals(290, p.side) // 29 modules with the quiet zone, 10 pixels each
        assertEquals(p.side * p.side, p.argb.size)
        assertEquals(QrPicture.LIGHT, p.argb[39 * p.side + 45])
        assertEquals(QrPicture.LIGHT, p.argb[45 * p.side + 39])
        assertEquals(QrPicture.DARK, p.argb[40 * p.side + 40])
        assertEquals("too little room: one pixel per module", 29, QrPicture.pixels(qr, 5).side)
    }

    private companion object {
        const val MAX = 287
    }
}
