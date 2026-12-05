package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import dev.simbridge.link.audio.SoundGain
import dev.simbridge.server.AudioSource
import dev.simbridge.server.AudioWire
import dev.simbridge.server.CallAudioDevices
import dev.simbridge.server.Doubling
import dev.simbridge.server.SoundLog
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Call audio through the platform, as the shell UID. */
internal object ShellCallAudio : CallAudioDevices {
    private const val USAGE_CALL_ASSISTANT = 17
    private const val BUFFER_BYTES = 4 * AudioWire.FRAME_BYTES // 80 ms
    private const val CAPTURE_BUFFER_BYTES = 10 * AudioWire.FRAME_BYTES // 200 ms: room, not delay

    private const val LOOK_FRAMES = 50L
    private const val NOTHING = 100L
    private const val MOMENT = 20L

    /** On this phone, since the process began. */
    @Volatile
    private var floatWorks = false

    private val audio by lazy { FakeContext.instance.getSystemService(AudioManager::class.java) }

    override fun inCall() = audio.mode == AudioManager.MODE_IN_CALL && !EmergencyCall.now()

    override fun raisePriority() = Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

    override fun openCapture(source: AudioSource): CallAudioDevices.Capture = LiveCapture(source)

    private class Recording(val record: AudioRecord, val name: String, val isFloat: Boolean) {
        fun release() {
            runCatching { record.stop() }
            record.release()
        }
    }

    /** debug.simbridge.source: which sources are tried, in that order, instead of the app's. Never by itself. */
    private fun order(source: AudioSource, wish: String?) =
        (wish.orEmpty().split(',').mapNotNull { AudioSource.named(it.trim()) } + source).distinct()

    private fun record(source: AudioSource, wish: String?, mayFloat: Boolean): Recording =
        Kept.take() ?: ShellForeground.whileOnTop { anyRecord(source, wish, mayFloat) }

    /**
     * Android 11: a recording can begin only while the shell is in the foreground, which needs an unlocked screen, and a call mostly begins with the phone locked. So one
     * recording of the call's sound is begun while the screen is unlocked and no call goes on, and kept running for the calls after it; outside a call it hears nothing.
     */
    private object Kept {
        private const val LOOK_MS = 20_000L
        private var held: Recording? = null

        @Synchronized
        fun take(): Recording? {
            val it = held ?: return null
            held = null
            if (it.record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                it.release()
                return null
            }
            // What waited in it is not of this call.
            val old = ByteArray(AudioWire.FRAME_BYTES)
            while (it.record.read(old, 0, old.size, AudioRecord.READ_NON_BLOCKING) > 0) Unit
            SoundLog.out("capture kept: used")
            return it
        }

        /** False: one is kept already. */
        @Synchronized
        fun keep(recording: Recording): Boolean {
            if (held != null || recording.record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return false
            held = recording
            return true
        }

        @get:Synchronized val empty get() = held == null

        fun start() {
            if (!ShellForeground.needed) return
            Thread({
                while (true) {
                    runCatching { if (empty && !ShellCallAudio.inCall() && ShellForeground.mayCome()) arm() }
                    Thread.sleep(LOOK_MS)
                }
            }, "audio-kept").apply { isDaemon = true }.start()
        }

        private fun arm() {
            val fresh = runCatching { ShellForeground.whileOnTop { anyRecord(AudioSource.VOICE_DOWNLINK, null, false) } }.getOrNull() ?: return
            if (keep(fresh)) SoundLog.out("capture kept: ready") else fresh.release()
        }
    }

    /** Android 11 only: from now on a recording is kept ready for calls. */
    fun keepReady() = Kept.start()

    private fun anyRecord(source: AudioSource, wish: String?, mayFloat: Boolean): Recording {
        var failure: RuntimeException? = null
        for (s in order(source, wish)) for (float in if (mayFloat && s != AudioSource.DOWNLINK_EXTRACTION) listOf(true, false) else listOf(false)) {
            try {
                val record = if (s == AudioSource.DOWNLINK_EXTRACTION) extraction() else capture(s, float)
                try {
                    check(record.state == AudioRecord.STATE_INITIALIZED) { "capture not initialized" }
                    record.startRecording()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "capture did not start" }
                } catch (e: RuntimeException) {
                    record.release()
                    throw e
                }
                return Recording(record, s.short + if (float) "/float" else "/16", float)
            } catch (e: RuntimeException) {
                failure = e
            }
        }
        throw checkNotNull(failure)
    }

    private class LiveCapture(private val source: AudioSource) : CallAudioDevices.Capture {
        private val lock = Any()
        private var wish = DebugProps.text("source")
        private var mayFloat = DebugProps.number("float") != 0

        @Volatile private var open = true

        @Volatile private var now = record(source, wish, mayFloat)
        private val samples = FloatArray(AudioWire.FRAME_BYTES / 2)
        private var frames = 0L
        private var heard = false
        private var changedAt = 0L

        override var doubled = 0
            private set
        override val bufferMs get() = now.record.run { bufferSizeInFrames * 1_000 / sampleRate }
        override val name get() = now.name

        override fun read(frame: ByteArray): Boolean {
            look()
            val current = now
            val count = if (current.isFloat) samples.size else frame.size
            var done = 0
            while (done < count) {
                if (!open) return false
                val n = if (current.isFloat) current.record.read(samples, done, count - done, AudioRecord.READ_BLOCKING) else current.record.read(frame, done, count - done)
                if (n < 0 || (n == 0 && !open)) return false
                if (n == 0) Thread.sleep(5)
                done += n
            }
            doubled = if (current.isFloat) Doubling.pack(samples, frame) else 0
            if (!heard) heard = frame.any { it != 0.toByte() }
            frames++
            return true
        }

        private fun look() {
            fallBack()
            if (frames % LOOK_FRAMES != 0L) return
            val wished = DebugProps.text("source")
            if (wished == wish) return
            wish = wished
            replace()
        }

        /**
         * Nothing at all for 2 s: the other side may be silent (a call that is dialled is, for seconds), or this phone may not know what to do with it, and 16 bit is known to work. So that
         * is listened to for a moment, and is kept only if something is there; it is much coarser for a quiet voice. Never where the float was heard before.
         */
        private fun fallBack() {
            if (heard) {
                if (now.isFloat) floatWorks = true
                return
            }
            if (floatWorks || DebugProps.number("float") == 0) return
            val since = frames - changedAt
            if (since < if (now.isFloat) NOTHING else MOMENT) return
            changedAt = frames
            mayFloat = !now.isFloat
            replace()
        }

        private fun replace() {
            // A new one could not begin with the screen locked, and the kept one must not be lost.
            if (ShellForeground.needed) return
            val fresh = runCatching { record(source, wish, mayFloat) }.getOrNull() ?: return
            val old = synchronized(lock) {
                if (open) now.also { now = fresh } else fresh
            }
            old.release()
        }

        override fun close() = synchronized(lock) {
            if (!open) return
            open = false
            if (!ShellForeground.needed || !Kept.keep(now)) now.release()
        }
    }

    override fun openInjection(): CallAudioDevices.Injection? {
        for ((method, make) in listOf(1 to ::api33Track, 2 to ::telephonyTrack, 3 to ::assistantTrack)) {
            val track = runCatching { make() }.getOrNull() ?: continue
            // A track that does not go into the call would be heard in the room instead.
            val written = runCatching {
                check(track.state == AudioTrack.STATE_INITIALIZED)
                DebugProps.int("track_ms")?.let { track.bufferSizeInFrames = it * track.sampleRate / 1_000 }
                track.play()
                check(track.playState == AudioTrack.PLAYSTATE_PLAYING)
                val first = ByteArray(AudioWire.FRAME_BYTES)
                check(track.write(first, 0, first.size) == first.size)
                routedToCall(track)?.plus(first.size)
            }.getOrNull()
            if (written != null) return injection(method, track, written)
            runCatching { track.release() }
        }
        return null
    }

    /** The route is known only a moment after the first samples. The bytes written for that, null if it is another one. */
    private fun routedToCall(track: AudioTrack): Int? {
        val silence = ByteArray(AudioWire.FRAME_BYTES)
        var written = 0
        repeat(15) {
            track.routedDevice?.let { return if (it.type == AudioDeviceInfo.TYPE_TELEPHONY) written else null }
            written += maxOf(0, track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING))
            Thread.sleep(20)
        }
        return null
    }

    /** Levels of what this phone says it sends, until closed; nothing of it is kept. Null: it does not let us. */
    fun uplink(heard: (Int) -> Unit): Closeable? {
        val record = runCatching {
            ShellForeground.whileOnTop {
                val record = capture(AudioSource.VOICE_UPLINK, float = false)
                try {
                    check(record.state == AudioRecord.STATE_INITIALIZED)
                    record.startRecording()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                } catch (e: RuntimeException) {
                    record.release()
                    throw e
                }
                record
            }
        }.getOrNull() ?: return null
        val open = AtomicBoolean(true)
        Thread({
            val frame = ByteArray(AudioWire.FRAME_BYTES)
            var done = 0
            while (open.get()) {
                val n = runCatching { record.read(frame, done, frame.size - done) }.getOrDefault(-1)
                if (n < 0) break
                if (n == 0) Thread.sleep(5)
                done += n
                if (done < frame.size) continue
                done = 0
                heard(SoundGain.peakDb(frame))
            }
            frame.fill(0)
            runCatching { record.stop() }
            record.release()
        }, "audio-uplink").apply { isDaemon = true }.start()
        return Closeable { open.set(false) }
    }

    private fun injection(id: Int, track: AudioTrack, before: Int) = object : CallAudioDevices.Injection {
        override val method = id

        @Volatile private var open = true
        private var written = before.toLong() // bytes
        override val bufferMs = track.bufferSizeInFrames * 1_000 / track.sampleRate
        override val queuedMs get() = ((written / 2 - (track.playbackHeadPosition.toLong() and 0xffffffffL)) * 1_000 / track.sampleRate).toInt()
        override val underruns get() = track.underrunCount

        /** Android may not know for a moment. */
        override val goesToCall get() = !open || track.routedDevice?.let { it.type == AudioDeviceInfo.TYPE_TELEPHONY } != false

        override fun write(frame: ByteArray): Boolean {
            var done = 0
            while (done < frame.size) {
                if (!open) return false
                val n = track.write(frame, done, frame.size - done)
                if (n < 0) return false
                if (n == 0) Thread.sleep(5)
                done += n
            }
            written += done
            return open
        }

        override fun close() {
            open = false
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            track.release()
        }
    }

    @SuppressLint("MissingPermission") // runs as the shell UID, which holds RECORD_AUDIO; the app does not ask for it
    private fun capture(source: AudioSource, float: Boolean): AudioRecord {
        val id = when (source) {
            AudioSource.VOICE_CALL -> MediaRecorder.AudioSource.VOICE_CALL
            AudioSource.VOICE_UPLINK -> MediaRecorder.AudioSource.VOICE_UPLINK
            AudioSource.VOICE_DOWNLINK, AudioSource.DOWNLINK_EXTRACTION -> MediaRecorder.AudioSource.VOICE_DOWNLINK
        }
        val format = if (float) Pcm.floatFormat else Pcm.format
        val min = AudioRecord.getMinBufferSize(Pcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, format.encoding)
        return AudioRecord.Builder().ofShell().setAudioSource(id)
            .setAudioFormat(format).setBufferSizeInBytes(maxOf(min, if (float) 2 * CAPTURE_BUFFER_BYTES else CAPTURE_BUFFER_BYTES)).build()
    }

    private fun extraction(): AudioRecord {
        check(Build.VERSION.SDK_INT >= 33)
        return AudioManager::class.java.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java).invoke(audio, Pcm.format) as AudioRecord
    }

    private fun api33Track(): AudioTrack {
        check(Build.VERSION.SDK_INT >= 33)
        return AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java).invoke(audio, Pcm.outFormat) as AudioTrack
    }

    private fun telephonyTrack(): AudioTrack {
        val device = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).first { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        return track(attributes().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()).also { check(it.setPreferredDevice(device)) }
    }

    private fun assistantTrack(): AudioTrack {
        val builder = attributes()
        AudioAttributes.Builder::class.java.getMethod("setSystemUsage", Int::class.javaPrimitiveType).invoke(builder, USAGE_CALL_ASSISTANT)
        return track(builder.build())
    }

    private fun attributes() = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)

    private fun track(attributes: AudioAttributes): AudioTrack {
        val min = AudioTrack.getMinBufferSize(Pcm.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(Pcm.outFormat).setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, BUFFER_BYTES)).build()
    }
}
