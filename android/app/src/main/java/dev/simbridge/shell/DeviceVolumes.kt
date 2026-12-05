package dev.simbridge.shell

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock

/**
 * The volume of calls on each device, through AudioDeviceVolumeManager (Android 13, a system API that the shell UID should be allowed to
 * use). Where that does not work, only the device that calls use now can be changed, with the ordinary call.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object DeviceVolumes {
    private const val STREAM = AudioManager.STREAM_VOICE_CALL
    private const val ROLE_OUTPUT = 2

    private val types = linkedMapOf(
        Setting.VOICE_VOLUME_EARPIECE to AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        Setting.VOICE_VOLUME_SPEAKER to AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        Setting.VOICE_VOLUME_HEADSET to AudioDeviceInfo.TYPE_WIRED_HEADSET,
        Setting.VOICE_VOLUME_HEADPHONES to AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        Setting.VOICE_VOLUME_USB_HEADSET to AudioDeviceInfo.TYPE_USB_HEADSET,
        Setting.VOICE_VOLUME_USB to AudioDeviceInfo.TYPE_USB_DEVICE,
    )

    class Info(val index: Int, val min: Int, val max: Int, val muted: Boolean)

    private val context get() = FakeContext.instance
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }

    /** Made with our own context: the service wants the shell's package name. */
    private val manager: Any by lazy {
        val type = Class.forName("android.media.AudioDeviceVolumeManager")
        runCatching { type.getConstructor(Context::class.java).newInstance(context) }
            .getOrElse { checkNotNull(context.getSystemService("audio_device_volume")) { "no AudioDeviceVolumeManager" } }
    }
    private val volumeInfo by lazy { Class.forName("android.media.VolumeInfo") }
    private val builder by lazy { Class.forName("android.media.VolumeInfo\$Builder") }
    private val attributes by lazy { Class.forName("android.media.AudioDeviceAttributes") }

    private fun device(setting: Setting): Any =
        attributes.getConstructor(Int::class.java, Int::class.java, String::class.java).newInstance(ROLE_OUTPUT, types.getValue(setting), "")

    private fun wanted(index: Int?): Any {
        val b = builder.getConstructor(Int::class.java).newInstance(STREAM)
        if (index != null) builder.getMethod("setVolumeIndex", Int::class.java).invoke(b, index)
        return checkNotNull(builder.getMethod("build").invoke(b))
    }

    /** Throws when Android has no such thing, or does not let us. */
    fun info(setting: Setting): Info {
        val got = checkNotNull(manager.javaClass.getMethod("getDeviceVolume", volumeInfo, attributes).invoke(manager, wanted(null), device(setting)))
        fun number(name: String) = volumeInfo.getMethod(name).invoke(got) as Int
        return Info(number("getVolumeIndex"), number("getMinVolumeIndex"), number("getMaxVolumeIndex"), volumeInfo.getMethod("isMuted").invoke(got) as Boolean)
    }

    /** Throws like [info]. */
    fun set(setting: Setting, index: Int) {
        manager.javaClass.getMethod("setDeviceVolume", volumeInfo, attributes).invoke(manager, wanted(index), device(setting))
    }

    /** Each device has its own volume. Found out once, by asking. */
    private val perDevice by lazy { runCatching { info(Setting.VOICE_VOLUME_EARPIECE).let { it.min in 0 until it.max && it.index in it.min..it.max } }.getOrDefault(false) }

    /** What can be held now, with the lowest value. */
    fun lowest(): Map<Setting, Int> {
        val now = inUse()
        if (perDevice) return types.keys.sortedBy { it != now }.mapNotNull { s -> runCatching { s to info(s).min }.getOrNull() }.toMap()
        if (now == null || lastAudibleOrNull() == null) return emptyMap()
        return mapOf(now to audio.getStreamMinVolume(STREAM))
    }

    /** Null: it cannot be read now. */
    fun read(setting: Setting): Int? = runCatching { if (perDevice) info(setting).index else if (setting == inUse()) lastAudible() else null }.getOrNull()

    /** False: not now. Android refuses [set] for the device that calls use now (the test phone's earpiece), and takes the ordinary call there. */
    fun write(setting: Setting, index: Int): Boolean = VolumeWrite.write(
        index, isInUse = setting == inUse(), device = if (perDevice) { i -> set(setting, i) } else null, read = { read(setting) },
        stream = { audio.setStreamVolume(STREAM, it, 0) }, pause = SystemClock::sleep,
    )

    private fun lastAudibleOrNull(): Int? = runCatching { lastAudible() }.getOrNull()

    /** What [AudioManager.setStreamVolume] is about: as the audio service routes the stream, otherwise as the call says. */
    fun inUse(): Setting? {
        val mask = runCatching { AudioManager::class.java.getMethod("getDevicesForStream", Int::class.java).invoke(audio, STREAM) as Int }.getOrNull()
        // Another device than these is in use, such as [VirtualHeadset].
        if (mask != null && mask != 0) return VolumeWrite.ofMask(mask)
        return types.entries.firstOrNull { it.value == audio.callDevice }?.key
    }

    /** As it is, or as it would be without the mute. */
    private fun lastAudible(): Int =
        if (!audio.isStreamMute(STREAM)) audio.getStreamVolume(STREAM)
        else AudioManager::class.java.getMethod("getLastAudibleStreamVolume", Int::class.java).invoke(audio, STREAM) as Int
}
