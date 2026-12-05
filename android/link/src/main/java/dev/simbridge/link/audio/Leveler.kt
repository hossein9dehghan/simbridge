package dev.simbridge.link.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Brings the other party's voice to one loudness. On some phones (the test phone) the call is captured behind the voice volume: with the phone silenced it comes at -30 to -60 dBFS,
 * and at -9 in the moment in which the phone forgets that. So: a gain of up to 42 dB that follows what is taken for speech, slowly upwards, and downwards at once, inside the
 * frame that would be too loud; what is still too loud bends softly towards full scale. What is suddenly loud for a moment only (the silence is made again every now and then,
 * [BRIEF]) is lowered for that moment, and the gain afterwards is what it was. Between words the gain stays as it is, and on sound without any speech it is
 * 30 dB at most. What is not speech leaves at [HUSH_DB] at most, so the noise of the capture (-80 dBFS on the test phone) is not heard as a hiss.
 *
 * Frames of 20 ms, 16 kHz mono 16 bit little-endian. No delay of its own. One thread. Stores and logs nothing.
 */
class Leveler(startDb: Double = 0.0) {
    /** False: only undoes the doubling. */
    var on = true

    /** Now, for the numbers. */
    var gainDb = startDb.coerceIn(0.0, MOST_DB)
        private set

    /** What speech needed last; worth to be remembered for a call that begins like this one ([hasHeard]). */
    var speechDb = gainDb
        private set

    /** Speech for [ENOUGH] frames at least. */
    val hasHeard get() = spoken >= ENOUGH

    private var spoken = 0
    private var quiet = 0

    /** How loud the room between words is, as RMS. */
    private var noiseDb = UNKNOWN_DB

    /** The loudest of the last words, sinking slowly. */
    var voiceDb = SILENT_DB
        private set
    private var factor = 10.0.pow(gainDb / 20)

    /** How much lower it is in a pause, and how long speech is over. */
    private var hushDb = 0.0
    private var over = 0

    /** Frames that are much louder than the voice until now. */
    private var jumps = 0
    private val isBrief get() = jumps in 1..BRIEF

    /** [doubled]: how often the samples were doubled before ([Doubling] of the app). [duckDb]: so much lower, because it is the own voice ([EchoGuard]). */
    fun apply(frame: ByteArray, doubled: Int = 0, duckDb: Double = 0.0): ByteArray {
        val scale = 1.0 / (1 shl doubled)
        if (!on) {
            if (doubled == 0) return frame
            return render(frame, scale, scale)
        }
        var peak = 0.0
        var sum = 0.0
        val n = frame.size / 2
        for (i in 0 until n) {
            val x = sample(frame, i) * scale
            peak = maxOf(peak, abs(x))
            sum += x * x
        }
        val peakDb = db(peak)
        val rmsDb = db(sqrt(sum / n))
        val echo = duckDb > 0
        if (!echo) follow(peakDb, rmsDb)
        val from = factor
        hush(rmsDb)
        var to = 10.0.pow((gainDb - maxOf(hushDb, duckDb)) / 20)
        // Too loud in this very frame: the whole frame is lower, not only its end.
        val most = if (peak > 0) 10.0.pow(CEILING_DB / 20) * FULL / peak else Double.MAX_VALUE
        var begin = from
        if (begin > most || to > most) {
            to = minOf(to, maxOf(most, if (echo) 0.0 else 1.0))
            begin = minOf(begin, to)
            if (!isBrief && !echo && hushDb == 0.0) gainDb = 20 * log10(to)
        }
        factor = to
        return render(frame, begin * scale, to * scale)
    }

    private fun follow(peakDb: Double, rmsDb: Double) {
        if (rmsDb > SILENT_DB) {
            noiseDb = when {
                noiseDb == UNKNOWN_DB -> rmsDb
                rmsDb < noiseDb -> maxOf(rmsDb, noiseDb - NOISE_DOWN)
                else -> minOf(rmsDb, noiseDb + NOISE_UP)
            }
        }
        val isSpeech = peakDb > GATE_DB && rmsDb > noiseDb + ABOVE_DB
        jumps = if (isSpeech && voiceDb > GATE_DB && peakDb > voiceDb + JUMP_DB) jumps + 1 else if (jumps > BRIEF) 0 else maxOf(0, jumps - 1)
        // A known voice gets louder in steps, so that a moment cannot creep in below the jump.
        val most = if (voiceDb > GATE_DB && jumps <= BRIEF) voiceDb + VOICE_UP else 0.0
        voiceDb = maxOf(if (isSpeech && !isBrief) minOf(peakDb, most) else SILENT_DB, voiceDb - VOICE_DOWN)
        if (isSpeech) {
            quiet = 0
            spoken++
            val wanted = (TARGET_DB - voiceDb).coerceIn(0.0, MOST_DB)
            gainDb = if (wanted > gainDb) minOf(wanted, gainDb + UP) else maxOf(wanted, gainDb - DOWN)
            speechDb = gainDb
        } else {
            quiet++
            // Never upwards. Where nobody has spoken for long, not more than noise deserves.
            if (quiet >= LONG && gainDb > NOISE_MOST_DB) gainDb = maxOf(NOISE_MOST_DB, gainDb - UP)
        }
    }

    /** Open within the frame in which speech begins; in a pause it closes slowly, and only as far as the noise asks for. */
    private fun hush(rmsDb: Double) {
        if (quiet == 0) over = 0 else over++
        // A tone, or music, is not noise of the capture.
        val wanted = if (over < HOLD || rmsDb > NOISE_DB) 0.0 else (rmsDb + gainDb - HUSH_DB).coerceIn(0.0, HUSH_MOST_DB)
        hushDb = if (wanted < hushDb) maxOf(wanted, hushDb - OPEN) else minOf(wanted, hushDb + CLOSE)
        if (over == 0) hushDb = 0.0
    }

    private fun render(frame: ByteArray, from: Double, to: Double): ByteArray {
        val out = ByteArray(frame.size)
        val n = frame.size / 2
        for (i in 0 until n) {
            val x = bend(sample(frame, i) * (from + (to - from) * i / n))
            out[2 * i] = x.toByte()
            out[2 * i + 1] = (x shr 8).toByte()
        }
        return out
    }

    private fun bend(x: Double): Int {
        val size = abs(x) / FULL
        if (size <= KNEE) return x.roundToInt()
        val bent = (KNEE + (1 - KNEE) * tanh((size - KNEE) / (1 - KNEE))) * FULL
        return (if (x < 0) -bent else bent).roundToInt()
    }

    companion object {
        const val TARGET_DB = -6.0
        const val MOST_DB = 42.0

        /** On what is not speech. */
        const val NOISE_MOST_DB = 30.0

        /** Nothing below is speech, whatever the noise. */
        const val GATE_DB = -75.0

        /** Speech is so much above what is between words. */
        private const val ABOVE_DB = 8.0

        /** No frame leaves louder. */
        private const val CEILING_DB = -2.0

        // In dB for each frame of 20 ms.
        private const val UP = 0.24 // 12 dB in a second
        private const val DOWN = 0.8
        private const val VOICE_DOWN = 0.12
        private const val VOICE_UP = 1.0
        private const val NOISE_UP = 0.03
        private const val NOISE_DOWN = 3.0

        /** A frame so much above the voice is another voice, or a moment: at most [BRIEF] frames. */
        private const val JUMP_DB = 6.0
        private const val BRIEF = 10

        /** The room between words, as RMS. */
        const val HUSH_DB = -66.0
        private const val HUSH_MOST_DB = 30.0
        private const val HOLD = 12
        private const val NOISE_DB = -62.0
        private const val OPEN = 6.0
        private const val CLOSE = 1.0

        private const val LONG = 100
        private const val ENOUGH = 100
        private const val SILENT_DB = -110.0
        private const val UNKNOWN_DB = 0.0
        private const val FULL = 32_767.0
        private const val KNEE = 0.8

        private fun sample(frame: ByteArray, i: Int): Int = (frame[2 * i].toInt() and 0xff) or (frame[2 * i + 1].toInt() shl 8)
        private fun db(x: Double) = if (x <= 0) SILENT_DB else maxOf(SILENT_DB, 20 * log10(x / 32_768.0))
    }
}
