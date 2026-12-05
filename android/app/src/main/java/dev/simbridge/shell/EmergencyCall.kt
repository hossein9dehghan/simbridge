package dev.simbridge.shell

import android.annotation.SuppressLint
import android.os.SystemClock
import android.telecom.TelecomManager

/**
 * Whether this phone is in an emergency call, as Telecom knows it, also when the app cannot see the call's number. Such a call is never
 * carried and never silenced, whatever the app asks. False when Android does not say.
 */
internal object EmergencyCall {
    private const val FRESH_MS = 250L
    private val telecom by lazy { FakeContext.instance.getSystemService(TelecomManager::class.java) }
    private var lookedMs = -FRESH_MS
    private var emergency = false

    @Synchronized
    fun now(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lookedMs >= FRESH_MS) {
            lookedMs = now
            emergency = look()
        }
        return emergency
    }

    @SuppressLint("DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun look(): Boolean = runCatching { TelecomManager::class.java.getMethod("isInEmergencyCall").invoke(telecom) as Boolean }.getOrDefault(false)
}
