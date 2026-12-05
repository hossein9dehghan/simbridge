package dev.simbridge.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallVerdictTest {
    private fun levels(loud: Double, zero: Double = 0.0) = Levels(48_000, loud - 6, loud - 20, loud, 1_000, 0, zero, 0)
    private val speech = levels(-30.0)
    private val quiet = levels(-80.0)
    private val zeros = levels(CallSignal.SILENCE_DB, 1.0)
    private fun match(value: Double, control: Double = 0.02, blocks: Int = 5) = Match(value, control, 40.0, -20.0, blocks)
    private fun flow(rate: Double = 16_000.0, glitches: Int = 0, error: String? = null) = Flow(12.0, rate, 22.0, glitches, 90.0, error)

    @Test fun duplex() {
        assertEquals(Answer.YES, CallVerdict.duplex(flow(), flow(), speech).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.duplex(flow(), flow(), quiet).answer)
        for (v in listOf(
            CallVerdict.duplex(flow(), flow(), zeros),
            CallVerdict.duplex(flow(rate = 15_000.0), flow(), speech),
            CallVerdict.duplex(flow(), flow(rate = 0.0), speech),
            CallVerdict.duplex(flow(glitches = 1), flow(), speech),
            CallVerdict.duplex(flow(), flow(glitches = 1), speech),
            CallVerdict.duplex(flow(error = "x"), flow(), speech),
            CallVerdict.duplex(flow(), flow(error = "x"), speech),
        )) assertEquals(v.why, Answer.NO, v.answer)
    }

    @Test fun localMicrophone() {
        assertEquals(Answer.YES, CallVerdict.localMic(speech, speech, match(0.6)).answer)
        assertEquals(Answer.NO, CallVerdict.localMic(quiet, speech, match(0.03)).answer)
        assertEquals(Answer.NO, CallVerdict.localMic(zeros, speech, match(0.0)).answer)
        assertEquals("sound, but not the voice", Answer.NO, CallVerdict.localMic(speech, speech, match(0.03)).answer)
        assertEquals("nobody spoke", Answer.UNCLEAR, CallVerdict.localMic(quiet, quiet, match(0.03)).answer)
        assertEquals("no uplink to compare", Answer.UNCLEAR, CallVerdict.localMic(quiet, null, null).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.localMic(speech, speech, null).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.localMic(null, speech, null).answer)
    }

    @Test fun injectedSound() {
        assertEquals(Answer.YES, CallVerdict.injectedIn(speech, match(0.5)).answer)
        assertEquals(Answer.NO, CallVerdict.injectedIn(speech, match(0.03)).answer)
        assertEquals("like chance", Answer.UNCLEAR, CallVerdict.injectedIn(speech, match(0.3, control = 0.2)).answer)
        assertEquals("weak but there", Answer.UNCLEAR, CallVerdict.injectedIn(speech, match(0.09, control = 0.01)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.injectedIn(zeros, match(0.0)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.injectedIn(speech, match(0.5, blocks = 2)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.injectedIn(null, null).answer)
    }

    @Test fun microphoneOff() {
        fun trial(heard: Int?, voice: Boolean?, applied: Boolean = true) = MicTrial("m", applied, 3, heard, voice, null)
        val base = trial(3, true)
        assertEquals(Answer.YES, CallVerdict.mic(base, trial(3, false)).answer)
        assertEquals("voice", Answer.NO, CallVerdict.mic(base, trial(3, true)).answer)
        assertEquals("injection gone too", Answer.NO, CallVerdict.mic(base, trial(0, false)).answer)
        assertEquals(Answer.NO, CallVerdict.mic(base, trial(3, false, applied = false)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.mic(base, trial(null, false)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.mic(base, trial(3, null)).answer)
        assertEquals("silent without it too", Answer.UNCLEAR, CallVerdict.mic(trial(3, false), trial(3, false)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.mic(trial(3, null), trial(3, false)).answer)
    }

    @Test fun earpieceOff() {
        fun trial(l: Levels?, silent: Boolean?, applied: Boolean = true) = EarTrial("e", applied, l, silent)
        val base = trial(speech, false)
        assertEquals(Answer.YES, CallVerdict.ear(base, trial(levels(-33.0), true)).answer)
        assertEquals(Answer.NO, CallVerdict.ear(base, trial(speech, false)).answer)
        assertEquals(Answer.UNCLEAR, CallVerdict.ear(base, trial(speech, null)).answer)
        assertEquals("capture died", Answer.NO, CallVerdict.ear(base, trial(zeros, true)).answer)
        assertEquals("capture quieter", Answer.NO, CallVerdict.ear(base, trial(levels(-45.0), true)).answer)
        assertEquals(Answer.NO, CallVerdict.ear(base, trial(null, true)).answer)
        assertEquals(Answer.NO, CallVerdict.ear(base, trial(speech, true, applied = false)).answer)
        assertEquals("nobody talked", Answer.UNCLEAR, CallVerdict.ear(trial(quiet, false), trial(quiet, true)).answer)
    }

    @Test fun answers() {
        assertEquals(3 to false, CallVerdict.parseMic("3 n"))
        assertEquals(0 to true, CallVerdict.parseMic(" 0Y "))
        assertEquals(null to null, CallVerdict.parseMic(""))
        assertEquals(4 to null, CallVerdict.parseMic("4"))
        assertEquals(listOf(false, true, true), CallVerdict.parseEar("BC", 3))
        assertEquals(listOf(false, true, true), CallVerdict.parseEar(" b, c", 3))
        assertEquals(listOf(false, false, false), CallVerdict.parseEar("0", 3))
        for (bad in listOf("", "x", "bd", "yes")) assertTrue(bad, CallVerdict.parseEar(bad, 3).all { it == null })
    }
}
