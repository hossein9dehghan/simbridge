package dev.simbridge.shell

import android.os.Build
import android.os.Process
import android.system.Os
import org.json.JSONObject
import kotlin.system.exitProcess

/**
 * What the shell UID runs of this app, started through adb:
 *
 *   CLASSPATH=<apk> app_process / dev.simbridge.shell.ShellMain <mode>
 *
 * modes: info (prints the phone's model and the UID, opens nothing), server [--replace] and server-selftest (see [ServerMain]),
 * audio-guard (started by the server, see [AudioGuardMain]). Debug builds have the probes of phase 0 as well ([ProbeTools]);
 * release builds cannot measure or store sound.
 */
object ShellMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.getOrNull(0) ?: "info"
        // The helper needs Android 10 at least, and 11 for anything a user can start (Versions.helper); 8 and 9 are told plainly.
        if (Build.VERSION.SDK_INT < 29 && mode != "info") {
            System.err.println("Android ${Build.VERSION.RELEASE} is too old for the helper")
            exitProcess(3)
        }
        Os.umask(0x3f) // 077
        if (mode == "audio-guard") AudioGuardMain.run(AudioGuardMain.stays(args))
        ProbeTools.early(mode, args)

        try {
            Workarounds.apply()
        } catch (t: Throwable) {
            Log.e("Workarounds failed — this Android build differs from what we expect", t)
            exitProcess(2)
        }
        when (mode) {
            "server" -> ServerMain.run(args)
            "server-selftest" -> ServerMain.selfTest()
            "info" -> {
                Log.i("device: ${deviceInfo()}")
                exitProcess(0)
            }
        }
        ProbeTools.run(mode, args)
        Log.i("unknown mode")
        exitProcess(1)
    }

    internal fun deviceInfo() = JSONObject()
        .put("manufacturer", Build.MANUFACTURER)
        .put("model", Build.MODEL)
        .put("device", Build.DEVICE)
        .put("sdk", Build.VERSION.SDK_INT)
        .put("release", Build.VERSION.RELEASE)
        .put("security_patch", Build.VERSION.SECURITY_PATCH)
        .put("fingerprint", Build.FINGERPRINT)
        .put("uid", Process.myUid())
}

/** Whose code a process that this one starts shall run: after an update of the app, the new one's, because the old file is gone. */
internal object ShellApk {
    @Volatile var path: String = System.getProperty("java.class.path").orEmpty()
}

internal object Log {
    fun i(msg: String) = println(msg)

    fun e(msg: String, t: Throwable) {
        System.err.println("$msg: ${rootCause(t)}")
        t.printStackTrace()
    }
}

internal fun rootCause(t: Throwable): Throwable {
    var c = t
    while (c.cause != null && c.cause !== c) c = c.cause!!
    return c
}
