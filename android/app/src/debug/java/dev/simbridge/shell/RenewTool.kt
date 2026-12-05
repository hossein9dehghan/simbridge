package dev.simbridge.shell

import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import dev.simbridge.server.AdbDump
import kotlin.system.exitProcess

/** `renew-probe`: what renewing the pairing would need, only read. Opens nothing, pairs nothing, prints no key. */
internal object RenewTool {
    private fun say(name: String, value: () -> Any?) = Log.i("$name: ${runCatching(value).getOrElse { rootCause(it).run { "(${javaClass.simpleName}: $message)" } }}")

    fun main(): Nothing {
        val context = FakeContext.instance
        Log.i("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), uid ${Process.myUid()}. Nothing is changed.")
        for (p in listOf("MANAGE_DEBUGGING", "DUMP")) {
            say("permission $p") { context.checkPermission("android.permission.$p", Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED }
        }
        say("methods of IAdbManager") {
            Class.forName("android.debug.IAdbManager").methods.filter { it.name in setOf("enablePairingByQrCode", "disablePairing", "getPairedDevices") }
                .map { m -> m.name + m.parameterTypes.joinToString(", ", "(", ")") { it.simpleName } }
        }
        say("wireless debugging on") { ShellRenew.wireless() }
        say("screen on") { ShellRenew.screenOn() }
        val dump = ShellRenew.dump()
        say("dumpsys adb") { dump?.let { "${it.length} characters" } ?: "(nothing)" }
        val keys = dump?.let(AdbDump::keys)
        say("keys that Android knows") { keys?.size ?: "(not readable)" }
        val now = System.currentTimeMillis()
        keys.orEmpty().forEach { key ->
            // The name after the key says whose it is; of others nothing is printed.
            val ours = Regex(Regex.escape(key) + " SimBridge@").containsMatchIn(dump.orEmpty())
            val last = AdbDump.lastMs(dump.orEmpty(), key)
            Log.i("key ${if (ours) "of SimBridge" else "of somebody else"} ${if (ours) AdbDump.short(key) else ""}: ${last?.let { "counted from ${(now - it) / 3_600_000} hours ago" } ?: "listed, age not readable"}")
        }
        // Renewing needs the key to be listed; the age is Android's if it can be read, otherwise the app's own date of the pairing.
        val ours = keys.orEmpty().filter { Regex(Regex.escape(it) + " SimBridge@").containsMatchIn(dump.orEmpty()) }
        Log.i(
            when {
                keys == null -> "renewing: no, Android does not tell its keys"
                ours.isEmpty() -> "renewing: no, none of the keys is SimBridge's"
                ours.any { AdbDump.lastMs(dump.orEmpty(), it) != null } -> "renewing: possible, counted from Android's own date"
                else -> "renewing: possible, counted from the app's date of the pairing (Android prints none)"
            },
        )
        System.out.flush()
        Runtime.getRuntime().halt(0)
        exitProcess(0)
    }
}
