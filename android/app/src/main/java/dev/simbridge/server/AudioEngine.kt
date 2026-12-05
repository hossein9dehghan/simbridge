package dev.simbridge.server

import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.link.audio.SoundGain
import dev.simbridge.link.audio.SoundMeter
import java.io.Closeable
import java.io.IOException

/** The phone call's sound as the shell process can reach it. */
internal interface CallAudioDevices {
    /** A call uses the phone's audio now. */
    fun inCall(): Boolean

    fun openCapture(source: AudioSource): Capture

    /** Null: no way works. */
    fun openInjection(): Injection?

    interface Capture : Closeable {
        /** Fills [frame] as time passes. False when it ended; [close] ends a waiting call. */
        fun read(frame: ByteArray): Boolean

        /** How often the frame that was read last was doubled, so that quiet sound keeps what is finer than 16 bit. */
        val doubled: Int get() = 0

        /** What the platform really gave, 0 = unknown. */
        val bufferMs: Int get() = 0

        /** Where it comes from, for the numbers. */
        val name: String get() = ""
    }

    interface Injection : Closeable {
        /** 1 API 33 uplink track, 2 TYPE_TELEPHONY, 3 USAGE_CALL_ASSISTANT. */
        val method: Int

        /** Takes [frame] when there is room, which is what paces us. False when it ended; [close] ends a waiting call. */
        fun write(frame: ByteArray): Boolean

        /** What the platform really gave, 0 = unknown. */
        val bufferMs: Int get() = 0

        /** It still goes into the call, as far as Android says. */
        val goesToCall: Boolean get() = true

        /** Written and not played yet, and how often there was nothing to play. For the thread that writes. */
        val queuedMs: Int get() = 0
        val underruns: Int get() = 0
    }

    /** For the calling thread, which moves audio. */
    fun raisePriority() {}
}

/** Silences this phone while somebody holds it. Nothing here may block. */
internal interface CallSilence {
    val state: PhoneSilence

    /** It may be held soon. */
    fun prepare() = Unit

    /** The iPhone takes a call: silent from now on, before its sound. [agoMs]: since it asked. */
    fun take(agoMs: Long) = Unit

    /** That call changed. */
    fun call(active: Boolean) = Unit

    /** That call is not the iPhone's, or nobody could be heard in it. */
    fun drop() = Unit

    /** The loudest of one frame that was captured, in dBFS. */
    fun level(db: Int) = Unit

    /** The same of one that went into the call. */
    fun said(db: Int) = Unit

    /** Whether such frames still go there; told while [judging]. */
    fun goes(toCall: Boolean) = Unit
    val judging: Boolean get() = false

    /** The sound ended by itself in the middle of a call, or did not begin. */
    fun broke(capture: Boolean) = Unit
    fun hold(owner: Any)

    /** What [owner] holds it for runs now: opening it may have undone what was silenced before. */
    fun opened(owner: Any) = Unit
    fun release(owner: Any)
}

/**
 * Moves call audio between [devices] and the session, in the shell process. Runs only while the phone is in a call and
 * the app keeps asking. Short queues that drop the oldest; nothing is stored or logged. No Android classes.
 */
internal class AudioEngine(
    private val devices: CallAudioDevices,
    private val silence: CallSilence? = null,
    /** Numbers for a problem report. */
    private val meters: () -> SoundMeter? = { null },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var run: Run? = null

    /** The iPhone's voice got into a call before, in this process. */
    private var injected = false

    /**
     * Returns the injection method, 0 = only listening works. [silent]: this phone should neither play the call nor send
     * its own microphone. Without injection it must: nobody could be heard. [expected]: injection has worked on this phone, so the silence
     * need not wait for it.
     */
    @Synchronized
    fun start(source: AudioSource, silent: Boolean = false, expected: Boolean = false): Int {
        val begun = nowMs()
        val owner = Any()
        val early = silent && silence != null && (expected || injected)
        if (early) silence?.hold(owner) // before the last one lets go: no gap. Nothing is silenced outside a call
        try {
            stop()
            awaitCall()
            val waited = nowMs()
            val capture = try {
                devices.openCapture(source)
            } catch (e: Exception) {
                silence?.broke(capture = true)
                throw e
            }
            val captured = nowMs()
            val injection = try {
                devices.openInjection()
            } catch (e: Exception) {
                null
            }
            if (injection != null) injected = true
            val times = listOf(waited - begun, captured - waited, nowMs() - captured)
            Run(owner, capture, injection).also { run = it }.begin(silent, early, times)
            return injection?.method ?: 0
        } catch (t: Throwable) {
            silence?.release(owner)
            throw t
        }
    }

    /** The app may hear of a call a moment before the phone's audio has it. */
    private fun awaitCall() {
        for (look in 0..CALL_LOOKS) {
            if (devices.inCall()) return
            if (look < CALL_LOOKS) Thread.sleep(CALL_LOOK_MS)
        }
        throw IOException("not in a call")
    }

    fun io(frames: List<ByteArray>): AudioWire.Answer {
        val current = synchronized(this) { run } ?: return AudioWire.Answer(0, 0, true, emptyList())
        return current.io(frames)
    }

    /** A call rings or is dialled, and may be carried. Opens nothing. */
    fun prepare() {
        silence?.prepare()
    }

    /** Only where injection has worked on this phone: the app knows. */
    fun take(agoMs: Long) {
        silence?.take(agoMs)
    }

    fun call(active: Boolean) {
        silence?.call(active)
    }

    fun drop() {
        silence?.drop()
    }

    /** The app is gone. */
    fun end() {
        drop()
        stop()
    }

    @Synchronized
    fun stop() {
        run?.end()
        run = null
    }

    private class Captured(val frame: ByteArray, val doubled: Int)

    private inner class Run(
        /** Of the silence. */
        private val owner: Any,
        private val capture: CallAudioDevices.Capture,
        private val injection: CallAudioDevices.Injection?,
    ) {
        private val lock = Object()
        private val captured = ArrayDeque<Captured>()
        private val toInject = ArrayDeque<ByteArray>()
        private var firstIndex = 0L
        private var ended = false
        private var lastRequest = nowMs()
        private val threads = ArrayList<Thread>()
        private val meter = meters()

        fun begin(silent: Boolean, early: Boolean, openMs: List<Long>) {
            when {
                injection == null -> {
                    silence?.release(owner)
                    silence?.drop()
                }
                early -> silence?.opened(owner)
                silent -> silence?.hold(owner)
            }
            meter?.let(::describe)
            meter?.show("open_ms", openMs.joinToString("/")) // waiting for the call, capture, injection
            threads += Thread({ guarded(capture = true, ::captureLoop) }, "audio-capture")
            if (injection != null) threads += Thread({ guarded(capture = false) { injectLoop(injection) } }, "audio-inject")
            threads += Thread({ guarded(capture = null, ::watch) }, "audio-watch")
            threads.forEach {
                it.isDaemon = true
                it.start()
            }
        }

        /** [capture]: of which direction it is. */
        private fun guarded(capture: Boolean?, loop: () -> Unit) {
            try {
                devices.raisePriority()
                loop()
            } catch (_: Exception) {
                // The device is gone. Nothing about it is worth a log line with audio around.
            }
            if (capture != null && !synchronized(lock) { ended } && devices.inCall()) silence?.broke(capture)
            end()
        }

        fun io(frames: List<ByteArray>): AudioWire.Answer = synchronized(lock) {
            lastRequest = nowMs()
            meter?.beat("io_gap_ms")
            for (f in frames) {
                if (toInject.size >= QUEUE) {
                    toInject.removeFirst()
                    meter?.count("inj_dropped")
                }
                toInject.addLast(f)
            }
            if (frames.isNotEmpty()) lock.notifyAll()
            meter?.max("inj_queue_ms", toInject.size * FRAME_MS)
            if (captured.isEmpty() && !ended) lock.wait(WAIT_MS)
            val out = ArrayList<Captured>()
            val index = firstIndex
            while (out.size < AudioWire.MAX_FRAMES && captured.isNotEmpty()) {
                out += captured.removeFirst()
                firstIndex++
            }
            AudioWire.Answer(index, toInject.size, ended, out.map { it.frame }, silence?.state ?: PhoneSilence.NONE, out.map { it.doubled })
        }

        private fun captureLoop() {
            while (true) {
                val frame = ByteArray(AudioWire.FRAME_BYTES)
                if (!capture.read(frame)) return
                val doubled = capture.doubled
                val db = SoundGain.peakDb(frame) - doubled * 6
                silence?.level(db)
                meter?.run {
                    beat("cap_gap_ms")
                    count("cap")
                    max("cap_db", db.toLong())
                    show("source", capture.name.ifEmpty { "-" })
                }
                synchronized(lock) {
                    if (ended) return
                    if (captured.size >= QUEUE) {
                        captured.removeFirst()
                        firstIndex++
                        meter?.count("cap_dropped")
                    }
                    captured.addLast(Captured(frame, doubled))
                    lock.notifyAll()
                }
            }
        }

        private fun injectLoop(injection: CallAudioDevices.Injection) {
            val silence = ByteArray(AudioWire.FRAME_BYTES)
            val grace = minOf(GRACE_MS, injection.bufferMs / 4L)
            var dry = true
            while (true) {
                val frame = synchronized(lock) {
                    // A silent frame in the middle of speech would be delay from then on. What the platform holds lasts
                    // longer than the wait, once; with nothing to say for longer there is no wait.
                    if (!dry) await(grace)
                    if (ended) return
                    toInject.removeFirstOrNull()
                }
                if (frame == null && !dry) meter?.count("inj_dry")
                dry = frame == null
                val begun = System.nanoTime()
                if (!injection.write(frame ?: silence)) return
                this@AudioEngine.silence?.said(if (frame == null) SoundGain.SILENCE_DB else SoundGain.peakDb(frame))
                meter?.let { measure(it, injection, begun) }
            }
        }

        /** Until there is something to inject, at most [ms]. */
        private fun await(ms: Long) {
            val end = System.nanoTime() + ms * 1_000_000
            while (toInject.isEmpty() && !ended) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return
                lock.wait(left)
            }
        }

        private fun measure(meter: SoundMeter, injection: CallAudioDevices.Injection, begunNs: Long) {
            meter.count("inj")
            meter.max("inj_write_ms", (System.nanoTime() - begunNs) / 1_000_000)
            meter.max("track_queue_ms", injection.queuedMs.toLong())
            meter.total("track_underruns", injection.underruns.toLong())
        }

        private fun describe(meter: SoundMeter) {
            meter.show("method", injection?.method ?: 0)
            meter.show("rec_buf_ms", capture.bufferMs)
            meter.show("track_buf_ms", injection?.bufferMs ?: 0)
            listOf("cap_dropped", "inj_dropped", "inj_dry").forEach { meter.count(it, 0) }
        }

        private fun watch() {
            var looks = 0
            while (true) {
                synchronized(lock) { if (ended || nowMs() - lastRequest >= SILENT_MS) return }
                if (!devices.inCall()) return
                if (injection != null && silence?.judging == true && looks++ % ROUTE_LOOKS == 0) silence.goes(injection.goesToCall)
                meter?.tick()
                Thread.sleep(WATCH_MS)
            }
        }

        /** Any thread, any number of times. */
        fun end() {
            synchronized(lock) {
                if (ended) return
                ended = true
                captured.clear()
                toInject.clear()
                lock.notifyAll()
            }
            silence?.release(owner)
            runCatching { capture.close() }
            runCatching { injection?.close() }
        }
    }

    companion object {
        /** Frames kept in each direction, 100 ms. Samsung delivers captured audio in pieces of 60 ms. */
        const val QUEUE = 5
        const val WAIT_MS = 25L
        const val FRAME_MS = 20L

        /** One round of the app may come this much late. */
        const val GRACE_MS = 20L
        const val SILENT_MS = 2_000L
        const val CALL_LOOKS = 60
        const val CALL_LOOK_MS = 10L
        const val WATCH_MS = 100L
        const val ROUTE_LOOKS = 4
    }
}
