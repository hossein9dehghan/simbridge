package dev.simbridge.shell

import android.app.KeyguardManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Android 11 lets a process start recording only while it is in the foreground, and the shell UID has no window. So for that moment an
 * activity of the shell package is shown, as scrcpy does it (Apache-2.0). It needs an unlocked phone. Later versions do not need it.
 */
internal object ShellForeground {
    private const val TAG = "SimBridge.srv"
    private const val ACTIVITY = "com.android.shell/.HeapDumpActivity"
    private const val TRIES = 10
    private const val TRY_MS = 100L

    val needed get() = Build.VERSION.SDK_INT == 30

    /** [open] once, or on Android 11 again and again while the shell is in the foreground. */
    fun <T> whileOnTop(open: () -> T): T {
        if (!needed) return open()
        val first = runCatching(open)
        if (first.isSuccess) return first.getOrThrow()
        // Behind the lock screen it cannot come forward; the screen would only flash.
        if (!mayCome()) throw first.exceptionOrNull()!!
        run("am", "start", "-n", ACTIVITY, "--activity-no-animation", "-f", "0x10000000")
        try {
            var failure = first.exceptionOrNull()!!
            repeat(TRIES) {
                Thread.sleep(TRY_MS)
                runCatching(open).onSuccess {
                    Log.i(TAG, "android 11: recording started in the foreground")
                    return it
                }.onFailure { failure = it }
            }
            Log.i(TAG, "android 11: recording refused also in the foreground; is the phone locked?")
            throw failure
        } finally {
            run("am", "force-stop", "com.android.shell")
        }
    }

    /** The screen is on and unlocked. True where it cannot be known. */
    fun mayCome(): Boolean = runCatching {
        val context = FakeContext.instance
        context.getSystemService(PowerManager::class.java).isInteractive && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    }.getOrDefault(true)

    private fun run(vararg command: String) {
        runCatching {
            val p = ProcessBuilder("/system/bin/" + command[0], *command.drop(1).toTypedArray())
                .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
            p.outputStream.close()
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
        }
    }
}
