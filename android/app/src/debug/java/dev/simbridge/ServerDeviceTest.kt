package dev.simbridge

import android.app.Activity
import android.app.Instrumentation
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import dev.simbridge.adb.AdbLog
import dev.simbridge.server.Attach
import dev.simbridge.server.AudioSource
import dev.simbridge.server.ServerLink
import dev.simbridge.server.Supervisor

/**
 * Device test for the persistent server without touching the screen:
 *
 *   adb shell am instrument -w -e steps enable,status,hold:5 dev.simbridge/.ServerDeviceTest
 *
 * Runs the app's real code in the app's own process. Steps: enable, status, hold:<seconds>,
 * source:<an AudioSource> (for the next call audio), disable, refused (wrong callers of the attach provider; they log under SimBridge.adb).
 * It cannot grant anything.
 */
class ServerDeviceTest : Instrumentation() {
    private lateinit var steps: List<String>
    private val started = SystemClock.elapsedRealtime()
    private var lines = 0

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        steps = arguments.getString("steps").orEmpty().split(',')
        start()
    }

    override fun onStart() {
        super.onStart()
        val link = ServerLink.get(targetContext)
        var last = ""
        runOnMainSync {
            link.listen { s ->
                val line = "${s.state}: ${s.detail}" + if (s.output.isEmpty()) "" else " | ${s.output.replace('\n', ' ')}"
                if (line != last) report(line)
                last = line
            }
        }
        var ok = true
        for (step in steps) {
            if (!ok) break
            report("step $step")
            ok = when (step.substringBefore(':')) {
                "enable" -> {
                    runOnMainSync { link.enable() }
                    until(90) { link.current.state == Supervisor.State.CONNECTED }
                }
                "status" -> {
                    runOnMainSync { link.showStatus() }
                    until(15) { "ping: ok" in link.current.output }
                }
                "disable" -> {
                    runOnMainSync { link.disable() }
                    until(20) { link.current.state == Supervisor.State.OFF }
                }
                "source" -> AudioSource.entries.firstOrNull { it.name.equals(step.substringAfter(':'), ignoreCase = true) }
                    ?.let { link.audioSource = it; true } ?: false
                "hold" -> {
                    SystemClock.sleep(step.substringAfter(':').toLong() * 1000)
                    true
                }
                "refused" -> {
                    val direct = runCatching { callAttach(targetContext) }.exceptionOrNull()
                    report("own process, uid ${Process.myUid()}: ${direct ?: "ACCEPTED"}")
                    report("holds the provider's permission: " + (targetContext.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED))
                    targetContext.startService(Intent(targetContext, AppUidCaller::class.java))
                    targetContext.startService(Intent(targetContext, IsolatedCaller::class.java))
                    SystemClock.sleep(3_000)
                    direct is SecurityException
                }
                else -> false
            }
        }
        report(if (ok) "RESULT ok" else "RESULT FAILED")
        finish(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle())
    }

    private fun report(line: String) = sendStatus(
        0,
        Bundle().apply { putString("l%02d".format(lines++), "+%.1fs %s".format((SystemClock.elapsedRealtime() - started) / 1000.0, line)) },
    )

    private fun until(seconds: Int, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + seconds * 1000L
        while (SystemClock.elapsedRealtime() < deadline) {
            var met = false
            runOnMainSync { met = condition() }
            if (met) return true
            SystemClock.sleep(50)
        }
        return false
    }
}

private const val PERMISSION = "android.permission.INTERACT_ACROSS_USERS_FULL"

private fun callAttach(context: Context) =
    context.contentResolver.call(Uri.parse("content://${Attach.AUTHORITY}"), Attach.METHOD, null, null)

/** Calls the attach provider over binder from its own process and logs the outcome. */
abstract class WrongCaller : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Thread {
            val result = runCatching { callAttach(this) }
            AdbLog.i("caller test: ${javaClass.simpleName} uid ${Process.myUid()} pid ${Process.myPid()}: ${result.exceptionOrNull() ?: "ACCEPTED ${result.getOrNull()}"}")
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }
}

class AppUidCaller : WrongCaller()

class IsolatedCaller : WrongCaller()
