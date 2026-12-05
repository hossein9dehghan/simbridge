package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import org.json.JSONObject
import java.io.File

/**
 * Tries every way we know to read call audio and measures what comes out.
 * Run it during an active call while the *remote* party is talking: a working
 * downlink source shows a level well above the silence floor (about -90 dBFS).
 */
internal class CaptureProbe(private val outDir: File, private val seconds: Int) {

    private val ctx = FakeContext.instance
    private val audioManager = ctx.getSystemService(AudioManager::class.java)

    private class Candidate(val name: String, val note: String, val create: () -> AudioRecord)

    private fun builder(source: Int) = AudioRecord.Builder()
        .ofShell()
        .setAudioSource(source)
        .setAudioFormat(Pcm.format)
        .setBufferSizeInBytes(bufferBytes())

    private fun bufferBytes() = maxOf(
        AudioRecord.getMinBufferSize(Pcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4,
        Pcm.SAMPLE_RATE, // 0.5 s
    )

    @SuppressLint("MissingPermission") // runs as the shell UID, which holds RECORD_AUDIO; the app does not ask for it
    private val candidates = listOf(
        Candidate("voice_downlink", "remote party only — what the product needs") {
            builder(MediaRecorder.AudioSource.VOICE_DOWNLINK).build()
        },
        Candidate("voice_call", "both directions mixed") {
            builder(MediaRecorder.AudioSource.VOICE_CALL).build()
        },
        Candidate("voice_uplink", "local side only (shows whether injected audio reaches the call)") {
            builder(MediaRecorder.AudioSource.VOICE_UPLINK).build()
        },
        Candidate("downlink_extraction_api33", "AudioManager.getCallDownlinkExtractionAudioRecord") {
            check(Build.VERSION.SDK_INT >= 33) { "needs Android 13" }
            AudioManager::class.java
                .getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                .invoke(audioManager, Pcm.format) as AudioRecord
        },
        Candidate("mic", "control: plain microphone, proves AudioRecord works at all") {
            builder(MediaRecorder.AudioSource.MIC).build()
        },
    )

    fun run(): List<JSONObject> = candidates.map { c ->
        Log.i("capture ${c.name} (${c.note}) for ${seconds}s…")
        val result = JSONObject().put("name", c.name).put("note", c.note)
        try {
            record(c, result)
        } catch (t: Throwable) {
            val root = rootCause(t)
            result.put("ok", false).put("error", "${root.javaClass.simpleName}: ${root.message}")
        }
        Log.i("  → ${summary(result)}")
        result
    }

    private fun record(c: Candidate, result: JSONObject) {
        val rec = c.create()
        try {
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord not initialized (permission or policy)" }
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "startRecording() did not start" }

            val total = Pcm.SAMPLE_RATE * seconds
            val samples = ShortArray(total)
            var n = 0
            while (n < total) {
                val r = rec.read(samples, n, minOf(1600, total - n))
                if (r < 0) error("read() returned $r")
                n += r
            }
            rec.stop()

            val stats = ProbeSound.stats(samples, n)
            val wav = File(outDir, "capture-${c.name}.wav")
            ProbeSound.writeWav(wav, samples, n)
            result.put("ok", true)
                .put("rms_dbfs", if (stats.rmsDbfs.isInfinite()) -999.0 else stats.rmsDbfs)
                .put("peak", stats.peak)
                .put("has_signal", stats.rmsDbfs > -60.0)
                .put("file", wav.name)
        } finally {
            rec.release()
        }
    }

    private fun summary(r: JSONObject): String =
        if (r.optBoolean("ok")) {
            "ok, rms %.1f dBFS, peak %d%s".format(
                r.getDouble("rms_dbfs"), r.getInt("peak"),
                if (r.getBoolean("has_signal")) "  ✔ signal" else "  (silence)",
            )
        } else {
            "FAILED: ${r.optString("error")}"
        }
}
