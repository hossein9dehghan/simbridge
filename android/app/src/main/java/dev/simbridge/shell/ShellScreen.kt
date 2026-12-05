package dev.simbridge.shell

import android.annotation.SuppressLint
import android.hardware.input.InputManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Turns the display off as the sleep key does: unlike the power key, it never turns it on and never ends a call. The shell may inject events. */
internal object ShellScreen {
    private const val ASYNC = 0
    private val power by lazy { FakeContext.instance.getSystemService(PowerManager::class.java) }

    /** How, for the probe. */
    fun off(): String {
        if (!ShellSilence.mayTake()) throw IOException("in a call that is not the iPhone's")
        if (!power.isInteractive) return "was off"
        if (inject()) return "injected"
        command()
        return "by command"
    }

    private fun inject(): Boolean {
        val down = SystemClock.uptimeMillis()
        return listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).all { action ->
            val key = KeyEvent(down, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_SLEEP, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            runCatching { injectEvent(key) }.getOrDefault(false)
        }
    }

    /** The method of the manager, not its static instance: that one moved to another class in Android 14. */
    @SuppressLint("DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun injectEvent(event: InputEvent): Boolean {
        val input = FakeContext.instance.getSystemService(InputManager::class.java)
        return InputManager::class.java.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java).invoke(input, event, ASYNC) as Boolean
    }

    /** Slower: on Android 10 it starts a whole process of Java. */
    private fun command() {
        val p = ProcessBuilder("/system/bin/input", "keyevent", KeyEvent.KEYCODE_SLEEP.toString()).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        p.outputStream.close()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw IOException("input timed out")
        }
        if (p.exitValue() != 0) throw IOException("input: exit ${p.exitValue()}")
    }
}
