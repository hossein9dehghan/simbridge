package dev.simbridge.link

import android.app.AppOpsManager
import android.app.Notification
import android.app.Service
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.Executor

/**
 * The calls that Android 8 and 9 (API 26 to 28) do not have yet, each with what they had instead. Everything else that differs is
 * where it is used; `docs/android-versions.md` has the list.
 */
object OldAndroid {
    /** A type of foreground service is from Android 10; before that the manifest's type is not read and none is given. */
    fun startForeground(service: Service, id: Int, notification: Notification, type: Int) {
        if (Build.VERSION.SDK_INT >= 29) service.startForeground(id, notification, type) else service.startForeground(id, notification)
    }

    /** `SubscriptionManager.isValidSubscriptionId` is from Android 10; it is this comparison. */
    fun validSubscription(id: Int): Boolean = id >= 0

    /** `Context.getMainExecutor` is from Android 9. */
    fun mainExecutor(context: Context): Executor = if (Build.VERSION.SDK_INT >= 28) context.mainExecutor else MainThread

    private object MainThread : Executor {
        private val handler = Handler(Looper.getMainLooper())

        override fun execute(command: Runnable) {
            if (!handler.post(command)) throw java.util.concurrent.RejectedExecutionException()
        }
    }

    /** `LocationManager.isLocationEnabled` is from Android 9; before, the setting says it. */
    @Suppress("DEPRECATION")
    fun locationOn(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 28) return context.getSystemService(android.location.LocationManager::class.java).isLocationEnabled
        val mode = Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF)
        return mode != Settings.Secure.LOCATION_MODE_OFF
    }

    /** `unsafeCheckOpNoThrow` is the new name, from Android 10, of `checkOpNoThrow`. */
    @Suppress("DEPRECATION")
    fun checkOp(context: Context, op: String, uid: Int, packageName: String): Int {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, uid, packageName) else ops.checkOpNoThrow(op, uid, packageName)
    }
}
