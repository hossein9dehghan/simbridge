package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import kotlin.math.abs

internal enum class Source(val id: Int) {
    DOWNLINK(MediaRecorder.AudioSource.VOICE_DOWNLINK),
    UPLINK(MediaRecorder.AudioSource.VOICE_UPLINK),
    CALL(MediaRecorder.AudioSource.VOICE_CALL),
}

/** One running capture. The samples stay in memory and are overwritten by [wipe]. */
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal class Capture(val source: Source, maxSeconds: Double) {
    val samples = ShortArray((maxSeconds * CallSignal.RATE).toInt())
    @Volatile var count = 0
        private set
    /** When sample 0 was captured, about. */
    @Volatile var startNs = 0L
        private set
    var silenced: Boolean? = null
        private set
    var device: Int? = null
        private set
    /** Frames the phone says it captured, to see lost ones. */
    private var hardware: AudioTimestamp? = null
    private val openNs = System.nanoTime()
    @Volatile private var lastNs = 0L
    private var firstCount = 0
    private var firstNs = 0L
    private var maxGap = 0L
    private var longGaps = 0
    @Volatile private var error: String? = null
    @Volatile private var running = true
    private var record: AudioRecord? = null
    private val thread = Thread(::loop, "capture-$source")

    @SuppressLint("MissingPermission") // runs as the shell UID, which holds RECORD_AUDIO; the app does not ask for it
    fun start(): Capture {
        try {
            val min = AudioRecord.getMinBufferSize(CallSignal.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder().ofShell().setAudioSource(source.id).setAudioFormat(Pcm.format)
                .setBufferSizeInBytes(maxOf(min, CallSignal.RATE / 5 * 2)) // 200 ms
                .build()
            record = r
            check(r.state == AudioRecord.STATE_INITIALIZED) { "not initialized" }
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "did not start" }
            thread.start()
        } catch (t: Throwable) {
            error = describe(t)
        }
        return this
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val r = record ?: return
        try {
            while (running && count + CallSignal.BLOCK <= samples.size) {
                val n = r.read(samples, count, CallSignal.BLOCK)
                if (n < 0) error("read: $n")
                if (n == 0) {
                    Thread.sleep(5)
                    continue
                }
                val now = System.nanoTime()
                if (count == 0) {
                    startNs = now - n * 1_000_000_000L / CallSignal.RATE
                    firstNs = now
                    firstCount = n
                } else {
                    val gap = now - lastNs
                    maxGap = maxOf(maxGap, gap)
                    if (gap > GAP_NS) longGaps++
                }
                lastNs = now
                count += n
            }
        } catch (t: Throwable) {
            if (running) error = describe(t)
        }
    }

    fun stop(): Capture {
        val r = record ?: return this
        runCatching {
            r.activeRecordingConfiguration?.let {
                silenced = it.isClientSilenced
                device = it.audioDevice?.type
            }
            val t = AudioTimestamp()
            if (r.getTimestamp(t, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) hardware = t
        }
        running = false
        runCatching { r.stop() }
        thread.join(1_000)
        runCatching { r.release() }
        record = null
        if (count == 0 && error == null) error = "no samples came"
        return this
    }

    fun flow(): Flow {
        val seconds = (lastNs - firstNs) / 1e9
        return Flow(
            seconds, if (seconds > 0) (count - firstCount) / seconds else 0.0, maxGap / 1e6, longGaps,
            if (count == 0) -1.0 else (firstNs - openNs) / 1e6, error,
        )
    }

    /** Hardware frames minus delivered ones; buffered audio makes it a little positive. Null when unknown. */
    fun lostFrames(): Long? = hardware?.let { it.framePosition - count }

    fun levels(): Levels? = if (count == 0) null else Levels.of(samples, count)

    /** Index in a signal whose sample 0 was at [t0Ns]. */
    fun offsetIn(t0Ns: Long): Int = ((startNs - t0Ns) / 1e9 * CallSignal.RATE).toInt()

    fun wipe() = samples.fill(0)

    private companion object {
        const val GAP_NS = 60_000_000L
    }
}

/** Plays into the call's uplink with the API 33 track, 20 ms at a time. */
internal class Injection(private val signal: ShortArray) {
    @Volatile var startNs = 0L
        private set
    var route: Int? = null
        private set
    var bufferMs = 0.0
        private set
    var maxQueuedMs = 0.0
        private set
    @Volatile private var error: String? = null
    @Volatile private var running = true
    @Volatile private var written = 0L
    private var maxWrite = 0L
    private var underrunsAtOneSecond = -1
    private var underruns = 0
    private var firstMs = -1.0
    private var markNs = 0L
    private var markHead = 0L
    private var endNs = 0L
    private var endHead = 0L
    private var track: AudioTrack? = null
    private val thread = Thread(::loop, "inject")

    fun start(): Injection {
        try {
            val audio = FakeContext.instance.getSystemService(AudioManager::class.java)
            val t = AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                .invoke(audio, Pcm.outFormat) as AudioTrack
            track = t
            check(t.state == AudioTrack.STATE_INITIALIZED) { "not initialized" }
            bufferMs = t.bufferSizeInFrames * 1000.0 / t.sampleRate
            startNs = System.nanoTime()
            t.play()
            thread.start()
        } catch (t: Throwable) {
            error = describe(t)
        }
        return this
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val t = track ?: return
        val block = ShortArray(CallSignal.BLOCK)
        try {
            while (running) {
                for (i in block.indices) block[i] = signal.getOrElse((written + i).toInt()) { 0 }
                val before = System.nanoTime()
                val n = t.write(block, 0, block.size)
                if (!running) break
                if (n < 0) error("write: $n")
                written += n
                val now = System.nanoTime()
                maxWrite = maxOf(maxWrite, now - before)
                val head = t.playbackHeadPosition.toLong() and 0xffffffffL
                if (head > 0 && firstMs < 0) firstMs = (now - startNs) / 1e6
                maxQueuedMs = maxOf(maxQueuedMs, (written - head) * 1000.0 / CallSignal.RATE)
                if (underrunsAtOneSecond < 0 && now - startNs > 1_000_000_000L) {
                    underrunsAtOneSecond = t.underrunCount
                    markNs = now
                    markHead = head
                }
                underruns = t.underrunCount
                endNs = now
                endHead = head
                if (route == null) route = t.routedDevice?.type
            }
        } catch (e: Throwable) {
            if (running) error = describe(e)
        }
    }

    fun stop(): Injection {
        val t = track ?: return this
        running = false
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.stop() }
        thread.join(1_000)
        runCatching { t.release() }
        track = null
        return this
    }

    /** The rate is the one of the play position after the first second; the gap is the longest write. */
    fun flow(): Flow {
        val seconds = (endNs - markNs) / 1e9
        return Flow(
            (endNs - startNs) / 1e9, if (markNs > 0 && seconds > 0) (endHead - markHead) / seconds else 0.0,
            maxWrite / 1e6, if (underrunsAtOneSecond < 0) underruns else abs(underruns - underrunsAtOneSecond), firstMs, error,
        )
    }

    fun error() = error
}

internal fun describe(t: Throwable): String = rootCause(t).let { "${it.javaClass.simpleName}: ${it.message}" }
