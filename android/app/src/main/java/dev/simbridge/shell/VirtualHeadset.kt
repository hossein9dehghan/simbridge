package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.lang.reflect.Method

/**
 * A Bluetooth headset that does not exist: the call's sound goes to it, so neither the earpiece nor the loudspeaker plays anything and the phone's own microphone is not used, while
 * the call is captured as loud as ever. Told straight to the audio policy (the shell UID holds MODIFY_AUDIO_ROUTING), not to the audio service, so the phone shows no headset. It is
 * gone with a restart of the phone or of the audio server; otherwise it must be taken away. Heard on the test phone (Android 17) on 2026-11-25; a wired one does not exist there.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object VirtualHeadset {
    private const val ADDRESS = "02:53:42:00:5B:01"
    private const val OUT_SCO_HEADSET = 0x20
    private const val IN_SCO_HEADSET = 0x80000008.toInt()
    private const val PREFERRED = 1

    private val system by lazy { Class.forName("android.media.AudioSystem") }
    private val attributes by lazy { Class.forName("android.media.AudioDeviceAttributes") }
    private val speech by lazy { AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build() }

    private fun device(type: Int): Any =
        attributes.getDeclaredConstructor(Int::class.java, String::class.java).apply { isAccessible = true }.newInstance(type, ADDRESS)

    private fun method(name: String, vararg types: Class<*>): Method = system.getDeclaredMethod(name, *types).apply { isAccessible = true }

    /** Android 12 takes the device as one object, Android 11 its parts (format 0: the default). */
    private fun connect(type: Int, on: Boolean) {
        val state = if (on) 1 else 0
        runCatching { method("setDeviceConnectionState", attributes, Int::class.java, Int::class.java) }.fold(
            { it.invoke(null, device(type), state, 0) },
            { method("setDeviceConnectionState", Int::class.java, Int::class.java, String::class.java, String::class.java, Int::class.java).invoke(null, type, state, ADDRESS, "", 0) },
        )
    }

    /** The strategy that calls are routed by; the communication device of Telecom is one of its preferred devices. */
    private val strategy by lazy {
        val type = Class.forName("android.media.audiopolicy.AudioProductStrategy")
        val all = type.getMethod("getAudioProductStrategies").invoke(null) as List<*>
        val mine = all.first { type.getMethod("supportsAudioAttributes", AudioAttributes::class.java).invoke(it, speech) == true }
        type.getMethod("getId").invoke(mine) as Int
    }

    private fun forget() {
        val types = arrayOf<Class<*>>(Int::class.java, Int::class.java)
        val clear = runCatching { method("clearDevicesRoleForStrategy", *types) }.getOrElse {
            runCatching { method("removeDevicesRoleForStrategy", *types) }.getOrNull()
        }
        // Android 11 knows one preferred device per strategy.
        if (clear != null) clear.invoke(null, strategy, PREFERRED) else method("removePreferredDeviceForStrategy", Int::class.java).invoke(null, strategy)
    }

    /** Null: this Android does not say. */
    fun isRouted(): Boolean? = runCatching {
        val devices = runCatching { method("getDevicesForAttributes", AudioAttributes::class.java, Boolean::class.java).invoke(null, speech, false) }
            .getOrElse { method("getDevicesForAttributes", AudioAttributes::class.java).invoke(null, speech) } as List<*>
        devices.any { attributes.getMethod("getType").invoke(it) == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }.getOrNull()

    /** A headset of the user, over Bluetooth, USB or a wire: calls belong there. */
    fun hasReal(audio: AudioManager) = audio.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type in REAL && !(it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.address.endsWith(ADDRESS.takeLast(5), ignoreCase = true))
    }

    private val REAL = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
    )

    /**
     * Samsung's hardware layer refuses every sample for such a headset until it hears that the Bluetooth link for speech stands; the tones of a call then never end, and while they last
     * the phone rings at its earpiece (seen on the test phone on 2026-11-25).
     */
    private fun link(on: Boolean) {
        method("setParameters", String::class.java).invoke(null, if (on) "BT_SCO=on" else "BT_SCO=off")
    }

    /** Also again, when somebody changed the route. Throws where Android has no such thing. */
    fun on() {
        runCatching { link(true) }
        connect(OUT_SCO_HEADSET, true)
        connect(IN_SCO_HEADSET, true)
        runCatching { method("setDevicesRoleForStrategy", Int::class.java, Int::class.java, List::class.java) }.fold(
            { it.invoke(null, strategy, PREFERRED, listOf(device(OUT_SCO_HEADSET))) },
            { method("setPreferredDeviceForStrategy", Int::class.java, attributes).invoke(null, strategy, device(OUT_SCO_HEADSET)) },
        )
    }

    /** Every part, whatever happens to the others. */
    fun off() {
        for (part in listOf({ forget() }, { connect(IN_SCO_HEADSET, false) }, { connect(OUT_SCO_HEADSET, false) }, { link(false) })) runCatching(part)
        Thread({ runCatching(::flush) }, "audio-flush").apply { isDaemon = true }.start()
    }

    /** Where [off] was not enough: what waits in the output is let through with the link up, then everything is taken away once more. Blocks for some seconds. */
    fun offHard() {
        for (part in listOf({ link(true) }, ::flush, { forget() }, { connect(IN_SCO_HEADSET, false) }, { connect(OUT_SCO_HEADSET, false) }, { link(false) }, ::flush)) runCatching(part)
    }

    /** A little silence after it: what still waits in the phone's output comes to its end. */
    private fun flush() {
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val track = AudioTrack.Builder().setAudioAttributes(speech).setAudioFormat(format).setBufferSizeInBytes(RATE).build()
        try {
            track.play()
            val silence = ByteArray(RATE / 5)
            repeat(10) { track.write(silence, 0, silence.size) }
        } finally {
            track.release()
        }
    }

    private const val RATE = 48_000
}
