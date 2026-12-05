package dev.simbridge.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceNotesTest {
    private val notes = SilenceNotes("a/b:17/C/1:user", mic = MicNote.REACHES, open = Way.HEADSET, after = true)
        .with(Way.HEADSET, WayNote(works = true, silent = true)).with(Way.MUTE, WayNote(fault = Fault.NO_SOUND, faults = 4))

    @Test fun readBackAsTheyWere() {
        assertEquals(notes, SilenceNotes.decode(notes.encode(), notes.build))
        assertEquals(SilenceNotes("x"), SilenceNotes.decode(SilenceNotes("x").encode(), "x"))
    }

    @Test fun ofAnotherBuildOrNonsenseIsNothing() {
        for (text in listOf("", "\n", "way", notes.encode().replace("17", "18"), "simbridge-silence-1\n")) assertEquals(SilenceNotes(notes.build), SilenceNotes.decode(text, notes.build))
        val text = notes.encode()
        for (cut in 0..text.length) SilenceNotes.decode(text.take(cut), notes.build) // never throws
        val strange = "simbridge-silence-1 x\nway HEADSET true - 99 -\nway NOTHING true - 0 -\nmic LOUD\nopen NOBODY true\nnew thing\n"
        val read = SilenceNotes.decode(strange, "x")
        assertEquals(WayNote.OUT, read.of(Way.HEADSET).faults)
        assertEquals(MicNote.UNKNOWN, read.mic)
        assertNull(read.open)
    }

    @Test fun whatWorkedIsNotGivenUpForOneCall() {
        val works = WayNote().worked()
        assertFalse(works.failed(Fault.NO_SOUND).isOut)
        assertTrue(works.failed(Fault.NO_SOUND).works)
        assertTrue(works.failed(Fault.NO_SOUND).failed(Fault.NO_VOICE).isOut)
        assertFalse(works.failed(Fault.NO_SOUND).failed(Fault.NO_SOUND).works)
        assertTrue("but for its own sound after it", works.failed(Fault.OUTPUT).isOut)
        assertTrue(WayNote().failed(Fault.NO_SOUND).isOut)
        assertEquals(WayNote(works = true), works.failed(Fault.NO_SOUND).worked())
        var doubted = WayNote()
        repeat(3) { doubted = doubted.doubted() }
        assertFalse(doubted.isOut)
        assertTrue(doubted.doubted().isOut)
    }

    @Test fun order() {
        fun order(maker: String, sco: Boolean?) = PhoneProfile("m", "b", maker) { sco }.order
        assertEquals(listOf(Way.HEADSET, Way.MUTE), order("google", true))
        assertEquals(listOf(Way.MUTE), order("samsung", false))
        assertEquals(listOf(Way.HEADSET, Way.MUTE), order("samsung", null))
        assertEquals(listOf(Way.MUTE, Way.HEADSET), order("xiaomi", null))
    }

    // --- What the audio policy says

    private val old = """
        HW Modules dump:
          - HW Module 1:
            - name: primary
            - handle: 10
            - Declared devices:
              Device 1:
                - id: 1
                - tag name: Earpiece
                - type: AUDIO_DEVICE_OUT_EARPIECE
              Device 4:
                - tag name: BT SCO Headset
                - type: AUDIO_DEVICE_OUT_BLUETOOTH_SCO_HEADSET
          - HW Module 2:
            - name: a2dp
              Device 1:
                - type: AUDIO_DEVICE_OUT_BLUETOOTH_A2DP
    """.trimIndent()

    private val new = """
        AudioPolicyManager: 0xb400
         HW Modules dump:
         1. Handle: 10; "primary"
           - Declared devices (4):
              1. "Earpiece"
                 {AUDIO_DEVICE_OUT_EARPIECE, @:}
              3. "BT SCO Headset"
                 {AUDIO_DEVICE_OUT_BLUETOOTH_SCO_HEADSET, @:}
         2. Handle: 18; "a2dp"
              1. {AUDIO_DEVICE_OUT_BLUETOOTH_A2DP, @:}
    """.trimIndent()

    @Test fun scoIsLookedForInThePrimaryModule() {
        assertEquals(true, AudioPolicyText.hasSco(old))
        assertEquals(true, AudioPolicyText.hasSco(new))
        for (text in listOf(old, new)) {
            val line = text.lines().first { "BLUETOOTH_SCO" in it }
            assertEquals(false, AudioPolicyText.hasSco(text.replace(line, "")))
            assertEquals("in another module", false, AudioPolicyText.hasSco(text.replace(line, "") + "\n" + line))
        }
        assertNull(AudioPolicyText.hasSco(""))
        assertNull(AudioPolicyText.hasSco("Permission Denial: can't dump AudioPolicyManager from pid=1, uid=2000"))
        assertNull("no module of that name", AudioPolicyText.hasSco(new.replace("primary", "main")))
    }
}
