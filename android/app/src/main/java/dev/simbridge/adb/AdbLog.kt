package dev.simbridge.adb

import dev.simbridge.report.RecentErrors

/** Logcat tag "SimBridge.adb"; collected with `adb logcat -s SimBridge.adb`. */
internal object AdbLog {
    private const val TAG = "SimBridge.adb"

    fun i(msg: String) {
        android.util.Log.i(TAG, msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        if (t != null) RecentErrors.note(RecentErrors.Place.HELPER, t)
        android.util.Log.e(TAG, msg, t)
    }
}
