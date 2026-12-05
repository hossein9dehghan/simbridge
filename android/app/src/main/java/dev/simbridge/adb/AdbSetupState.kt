package dev.simbridge.adb

import android.os.Looper

/** What AdbSetupService is doing, for the status screen. Main thread only. Holds no secrets. */
internal object AdbSetupState {
    enum class Phase { IDLE, WORKING, DONE, FAILED }

    /** [output] is what ShellMain printed, shown on screen only. */
    data class Snapshot(val phase: Phase, val message: String, val output: String = "", val at: Long = 0)

    var current = Snapshot(Phase.IDLE, "Not started.")
        private set

    /** Set by the visible screen; gets every later change. */
    var listener: ((Snapshot) -> Unit)? = null

    fun set(phase: Phase, message: String, output: String = "") {
        check(Looper.myLooper() == Looper.getMainLooper())
        current = Snapshot(phase, message, output, System.currentTimeMillis())
        listener?.invoke(current)
    }
}
