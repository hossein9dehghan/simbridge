package dev.simbridge.link.contacts

import dev.simbridge.link.harness.FakeContacts.Companion.jpeg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Random

class ThumbnailsTest {
    /** One colour, 96 x 40, written by macOS with EXIF and tables before its size. */
    private val real = Base64.getDecoder().decode(
        "/9j/4AAQSkZJRgABAQAASABIAAD/4QBMRXhpZgAATU0AKgAAAAgAAYdpAAQAAAABAAAAGgAAAAAAA6ABAAMAAAABAAEAAKACAAQAAAABAAAAYKADAAQAAAABAAAAKAAAAAD/7QA4UGhvdG9zaG9wID" +
        "MuMAA4QklNBAQAAAAAAAA4QklNBCUAAAAAABDUHYzZjwCyBOmACZjs+EJ+/8AAEQgAKABgAwEiAAIRAQMRAf/EAB8AAAEFAQEBAQEBAAAAAAAAAAABAgMEBQYHCAkKC//EALUQAAIBAwMCBAMFBQQE" +
        "AAABfQECAwAEEQUSITFBBhNRYQcicRQygZGhCCNCscEVUtHwJDNicoIJChYXGBkaJSYnKCkqNDU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6g4SFhoeIiYqSk5SVlpeYmZqio6" +
        "Slpqeoqaqys7S1tre4ubrCw8TFxsfIycrS09TV1tfY2drh4uPk5ebn6Onq8fLz9PX29/j5+v/EAB8BAAMBAQEBAQEBAQEAAAAAAAABAgMEBQYHCAkKC//EALURAAIBAgQEAwQHBQQEAAECdwABAgMR" +
        "BAUhMQYSQVEHYXETIjKBCBRCkaGxwQkjM1LwFWJy0QoWJDThJfEXGBkaJicoKSo1Njc4OTpDREVGR0hJSlNUVVZXWFlaY2RlZmdoaWpzdHV2d3h5eoKDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqr" +
        "KztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uLj5OXm5+jp6vLz9PX29/j5+v/bAEMAAgICAgICAwICAwUDAwMFBgUFBQUGCAYGBgYGCAoICAgICAgKCgoKCgoKCgwMDAwMDA4ODg4ODw8PDw8PDw8P" +
        "D//bAEMBAgICBAQEBwQEBxALCQsQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEP/dAAQABv/aAAwDAQACEQMRAD8A+Q6KKK/Cz/VQKKKKACiiigAooooAKK" +
        "KKACiiigD/0PkOiiivws/1UCiiigAooooAKKKKACiiigAooooA/9H5Dooor8LP9VAooooAKKKKACiiigAooooAKKKKAP/Z",
    )
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGM4IScHAAK2AQU0pnWqAAAAAElFTkSuQmCC")

    @Test
    fun `real pictures`() {
        assertEquals(96 to 40, Thumbnails.size(real))
        assertTrue(Thumbnails.fits(real))
        assertNull(Thumbnails.size(png))
        assertFalse(Thumbnails.fits(png))
    }

    @Test
    fun `the limits themselves fit`() {
        assertTrue(Thumbnails.fits(jpeg(96, 96, 6 * 1024)))
        assertFalse(Thumbnails.fits(jpeg(96, 96, 6 * 1024 + 1)))
        assertFalse(Thumbnails.fits(jpeg(97, 96)))
        assertFalse(Thumbnails.fits(jpeg(96, 97)))
        assertFalse(Thumbnails.fits(jpeg(0, 96)))
        assertFalse(Thumbnails.fits(jpeg(96, 0)))
        assertFalse(Thumbnails.fits(jpeg(300, 1)))
    }

    @Test
    fun `broken pictures are not sent and do no harm`() {
        assertFalse(Thumbnails.fits(ByteArray(0)))
        for (n in real.indices) Thumbnails.size(real.copyOf(n))
        val random = Random(2)
        repeat(5_000) {
            val data = real.copyOf(300)
            repeat(4) { data[random.nextInt(300)] = random.nextInt().toByte() }
            Thumbnails.size(data)
            Thumbnails.size(ByteArray(random.nextInt(30)).also(random::nextBytes).also { b -> if (b.size > 1) { b[0] = -1; b[1] = 0xD8.toByte() } })
        }
        assertNull("a segment that goes back", Thumbnails.size(byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte(), 0, 0, -1, 0xC0.toByte(), 0, 11, 8, 0, 9, 0, 9)))
        assertNull("the size comes after the picture", Thumbnails.size(byteArrayOf(-1, 0xD8.toByte(), -1, 0xDA.toByte(), 0, 2, -1, 0xC0.toByte(), 0, 11, 8, 0, 9, 0, 9)))
        assertEquals("tables before it, and fill bytes", 9 to 8, Thumbnails.size(
            byteArrayOf(-1, 0xD8.toByte(), -1, 0xC4.toByte(), 0, 2, -1, 0x01, -1, -1, 0xC2.toByte(), 0, 11, 8, 0, 8, 0, 9, 1, 1),
        ))
    }
}
