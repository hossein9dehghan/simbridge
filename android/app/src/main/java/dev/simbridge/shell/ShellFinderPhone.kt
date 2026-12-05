package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** [SilenceFinder]'s questions to the real phone. Nothing here was answered by a phone yet: the only one that was measured needs none of it. */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object ShellFinderPhone : FinderPhone {
    private val audio by lazy { FakeContext.instance.getSystemService(AudioManager::class.java) }

    override fun hasRealHeadset() = runCatching { VirtualHeadset.hasReal(audio) }.getOrDefault(true)

    override fun isIdle() = audio.mode == AudioManager.MODE_NORMAL

    /** Where a ring would be played now; with a headset of the user it is played there too. */
    @SuppressLint("InlinedApi") // a number of older versions too
    override fun ringsLoud(): Boolean? = runCatching {
        val ring = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
        val system = Class.forName("android.media.AudioSystem")
        val devices = system.getDeclaredMethod("getDevicesForAttributes", AudioAttributes::class.java, Boolean::class.java).apply { isAccessible = true }.invoke(null, ring, false) as List<*>
        val types = devices.map { Class.forName("android.media.AudioDeviceAttributes").getMethod("getType").invoke(it) as Int }
        if (types.isEmpty()) null else types.any { it == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || it == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE || it !in OWN }
    }.getOrNull()

    /** Silence, for half a second: an output that takes no samples does not move on. */
    override fun outputIsFree(): Boolean? = runCatching {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val track = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format).setBufferSizeInBytes(RATE).build()
        try {
            track.play()
            val silence = ByteArray(RATE)
            track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
            val end = SystemClock.uptimeMillis() + LOOK_MS
            while (SystemClock.uptimeMillis() < end) {
                if (track.playbackHeadPosition >= RATE / 10) return@runCatching true
                SystemClock.sleep(50)
            }
            false
        } finally {
            track.release()
        }
    }.getOrNull()

    override fun undoHard(way: Way) {
        when (way) {
            Way.HEADSET -> VirtualHeadset.offHard()
            Way.MUTE -> audio.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
        }
    }

    override fun openUplink(heard: (Int) -> Unit) = ShellCallAudio.uplink(heard)

    /** The shell may ask the audio service for what it knows. Null: it did not answer, or in words that are not known. */
    fun hasSco(): Boolean? = runCatching {
        val p = ProcessBuilder("/system/bin/dumpsys", "-t", "3", "media.audio_policy").redirectErrorStream(true).start()
        p.outputStream.close()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(1, TimeUnit.SECONDS)) p.destroyForcibly()
        AudioPolicyText.hasSco(text)
    }.getOrNull()

    private val OWN = setOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private const val RATE = 48_000
    private const val LOOK_MS = 1_500L
}

/** [SilenceNotes] beside the other files of the shell server; 0600: umask. */
internal object NotesFile : NotesStore {
    private val file = File("/data/local/tmp/simbridge-silence.known")

    override fun load(): String? = runCatching { file.readText() }.getOrNull()

    override fun save(text: String) {
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("cannot replace file")
    }
}
