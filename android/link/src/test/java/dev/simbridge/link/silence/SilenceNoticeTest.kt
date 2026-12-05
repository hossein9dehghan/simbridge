package dev.simbridge.link.silence

import dev.simbridge.link.FakeTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceNoticeTest {
    private val time = FakeTime()
    private val log = ArrayList<Boolean>()
    private val notice = SilenceNotice(
        object : SilenceNotice.View {
            override fun show() {
                log += true
            }

            override fun hide() {
                log += false
            }
        },
        time::later,
    )
    private val shown get() = log.lastOrNull() == true

    @Test
    fun `shown while this phone is silent, and kept alive`() {
        notice.onSilence(false)
        assertTrue(log.isEmpty())
        notice.onSilence(true)
        assertTrue(shown)
        notice.onSilence(true)
        assertEquals(1, log.size)
        time.advance(300_000)
        assertEquals("every minute", 6, log.size)
        assertTrue(SilenceNotice.AGAIN_MS * 2 < SilenceNotice.LIFE_MS)
        notice.onSilence(false)
        time.advance(SilenceNotice.GAP_MS)
        assertFalse(shown)
        val size = log.size
        time.advance(300_000)
        assertEquals("and no more", size, log.size)
    }

    @Test
    fun `sound that changes its way does not make it flicker`() {
        notice.onSilence(true)
        repeat(3) {
            notice.onSilence(false)
            time.advance(1_000)
            notice.onSilence(true)
            time.advance(5_000)
        }
        assertTrue(log.all { it })
        val waiting = time.waiting
        time.advance(60_000)
        assertTrue("one chain only: $waiting", time.waiting == 1)
    }

    @Test
    fun `the end of the call, or going on here, ends it at once`() {
        notice.onSilence(true)
        notice.end()
        assertFalse(shown)
        notice.onSilence(false)
        notice.end()
        assertEquals(listOf(true, false), log)
        time.advance(300_000)
        assertEquals(2, log.size)
        notice.onSilence(true)
        assertTrue("the next call", shown)
    }
}
