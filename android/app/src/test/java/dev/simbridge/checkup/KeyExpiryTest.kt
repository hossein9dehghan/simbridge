package dev.simbridge.checkup

import dev.simbridge.checkup.KeyExpiry.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyExpiryTest {
    @Test fun stages() {
        assertEquals(listOf(Stage.NONE, Stage.NONE, Stage.SOON, Stage.LAST_DAY, Stage.OVER, Stage.OVER), listOf(0, 4, 5, 6, 7, 40).map { KeyExpiry.stage(true, true, it) })
        assertEquals("unknown counts as limited", Stage.SOON, KeyExpiry.stage(true, null, 5))
        assertEquals("the user switched the limit off", Stage.NONE, KeyExpiry.stage(true, false, 9))
        assertEquals("the helper is not wanted", Stage.NONE, KeyExpiry.stage(false, true, 9))
        assertEquals("no pairing that we know of", Stage.NONE, KeyExpiry.stage(true, true, null))
    }

    @Test fun eachStageIsSaidOnceForAPairing() {
        var told: String? = null
        val said = ArrayList<Stage>()
        for (day in 0..20) {
            val stage = KeyExpiry.stage(true, true, day)
            repeat(2) { if (KeyExpiry.tell(stage, 1_000, told)) { said += stage; told = KeyExpiry.note(stage, 1_000) } }
        }
        assertEquals(listOf(Stage.SOON, Stage.LAST_DAY, Stage.OVER), said)
        assertTrue("paired again", KeyExpiry.tell(Stage.SOON, 2_000, told))
        assertTrue("a phone that was off", KeyExpiry.tell(Stage.OVER, 1_000, KeyExpiry.note(Stage.SOON, 1_000)))
        assertFalse(KeyExpiry.tell(Stage.NONE, 1_000, null))
        assertTrue("what cannot be read", KeyExpiry.tell(Stage.SOON, 1_000, "x y z"))
    }
}
