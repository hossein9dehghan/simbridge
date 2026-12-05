package dev.simbridge.server

import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.audio.EchoGuard
import dev.simbridge.link.audio.Leveler
import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.link.audio.SoundGain
import dev.simbridge.link.audio.SoundMeter
import kotlin.math.roundToInt

/** One use of the shell server's audio: asks again and again until closed or ended. No Android classes. */
internal class AudioPump(
    private val server: AudioRequests,
    private val source: AudioSource,
    private val callbacks: CallAudioPort.Callbacks,
    /** This phone should be silent meanwhile. */
    private val silent: Boolean = false,
    /** Injection has worked on this phone before. */
    private val expected: Boolean = false,
    /** Numbers for a problem report. */
    private val meter: SoundMeter? = null,
    /** The way the voice gets into the call, 0 = none. */
    private val onMethod: (Int) -> Unit = {},
    /** What the other party's voice needed in the last call that began silent; 0 = not known. */
    private val startDb: Double = 0.0,
    private val onLevel: (Double) -> Unit = {},
    private val knobsNow: () -> PumpKnobs = { PumpKnobs() },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The connection is in an unknown state. */
    private val onBroken: () -> Unit = {},
) : AutoCloseable, Runnable {
    @Volatile
    private var closed = false
    private val up = SoundGain()
    private val down = SoundGain()
    private val leveler = Leveler(if (silent && expected) startDb else 0.0)
    private val echo = EchoGuard()
    private var wasSilent = false
    private var knobs = PumpKnobs()
    private var lookedMs = Long.MIN_VALUE / 2

    override fun close() {
        closed = true
    }

    override fun run() {
        try {
            if (!closed) pump()
        } catch (_: RemoteError) {
            // It refused, for example outside a call.
        } catch (_: Exception) {
            onBroken()
        } finally {
            // Of use only where this phone is silent from the beginning.
            if (wasSilent && leveler.on && leveler.hasHeard) onLevel(leveler.speechDb)
            callbacks.onClosed()
        }
    }

    private fun pump() {
        onMethod(server.audioStart(source, silent, expected))
        var silence = PhoneSilence.NONE
        var queued = 0
        var ended = false
        while (!closed) {
            look()
            val frames = ArrayList<ByteArray>()
            while (queued + frames.size < knobs.target) frames += louder(up, "up", callbacks.nextUplink() ?: break)
            frames.forEach { echo.up(SoundGain.peakDb(it).toDouble()) }
            val begun = System.nanoTime()
            val answer = server.audioIo(frames)
            meter?.let { measure(it, begun, frames.size, answer) }
            queued = answer.queued
            ended = answer.ended
            if (answer.silence != silence) callbacks.onSilence(answer.silence.also { silence = it })
            if (ended) return
            wasSilent = silence.ear
            answer.frames.forEachIndexed { i, f ->
                val peak = SoundGain.peakDb(f) - 6 * answer.doubled[i]
                val isEcho = echo.down(peak.toDouble())
                meter?.max("down_db", peak.toLong())
                if (isEcho) meter?.count("echo")
                callbacks.onDownlink(answer.index + i, louder(down, "down", leveler.apply(f, answer.doubled[i], if (leveler.on) echo.duckDb else 0.0)))
            }
            meter?.show("level_db", leveler.gainDb.roundToInt())
            meter?.show("voice_db", leveler.voiceDb.roundToInt())
            meter?.show("echo_way", echo.lag?.let { "${it * 20}ms/-${echo.lossDb.roundToInt()}" } ?: "-")
        }
        server.audioStop()
    }

    private fun look() {
        val now = nowMs()
        if (now - lookedMs < LOOK_MS) return
        lookedMs = now
        knobs = knobsNow()
        up.db = knobs.uplinkDb
        down.db = knobs.downlinkDb
        leveler.on = knobs.level
        meter?.show("knobs", "${knobs.uplinkDb}/${knobs.downlinkDb}/${knobs.target}")
    }

    /** With the loudest sample of each line before (`_db`) and after (`_out_db`) the gain. */
    private fun louder(gain: SoundGain, name: String, frame: ByteArray): ByteArray {
        val out = gain.apply(frame)
        meter?.run {
            if (name == "up") max("up_db", SoundGain.peakDb(frame).toLong())
            max("${name}_out_db", SoundGain.peakDb(out).toLong())
        }
        return out
    }

    private fun measure(meter: SoundMeter, begunNs: Long, up: Int, answer: AudioWire.Answer) {
        meter.count("io")
        meter.count("up", up.toLong())
        meter.count("down", answer.frames.size.toLong())
        meter.max("io_ms", (System.nanoTime() - begunNs) / 1_000_000)
        meter.max("down_at_once", answer.frames.size.toLong())
        meter.show("silent", answer.silence.run { "${if (mic) "mic" else "-"}/${if (ear) "ear" else "-"}${if (takenBack) "/taken" else ""}" })
        meter.tick()
    }

    private companion object {
        const val LOOK_MS = 1_000L
    }
}
