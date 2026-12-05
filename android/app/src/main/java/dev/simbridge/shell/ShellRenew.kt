package dev.simbridge.shell

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.PowerManager
import dev.simbridge.server.AdbDump
import dev.simbridge.server.RenewEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [RenewEngine] on the real phone: reads with `dumpsys adb` and `settings get` (DUMP, nothing is changed by it), and uses two methods of IAdbManager
 * (MANAGE_DEBUGGING, which com.android.shell has): enablePairingByQrCode and disablePairing. Nothing else of that interface.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object ShellRenew : RenewEngine.World {
    private const val LIMIT = 512 * 1024
    private val power by lazy { FakeContext.instance.getSystemService(PowerManager::class.java) }

    private val service: Any by lazy {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "adb") as IBinder? ?: throw IOException("no adb service")
        checkNotNull(Class.forName("android.debug.IAdbManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder))
    }

    fun engine(): RenewEngine {
        val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, "renew").apply { isDaemon = true } }
        return RenewEngine(this, later = { ms, action -> thread.schedule({ runCatching(action) }, ms, TimeUnit.MILLISECONDS) })
    }

    override fun wireless() = run("/system/bin/cmd", "settings", "get", "global", "adb_wifi_enabled")?.trim() == "1"
    override fun screenOn() = power.isInteractive
    override fun known() = dump()?.let(AdbDump::known)

    /** Holds public keys: never logged. */
    fun dump(): String? = run("/system/bin/dumpsys", "adb")

    override fun open(name: String, password: String) {
        method("enablePairingByQrCode", String::class.java, String::class.java).invoke(service, name, password)
    }

    override fun close() {
        method("disablePairing").invoke(service)
    }

    fun method(name: String, vararg types: Class<*>) = Class.forName("android.debug.IAdbManager").getMethod(name, *types)

    /** Constants only. */
    private fun run(vararg command: String): String? = try {
        val p = ProcessBuilder(*command).redirectErrorStream(true).redirectInput(File("/dev/null")).start()
        val out = ByteArrayOutputStream()
        val reader = Thread({
            runCatching {
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = p.inputStream.read(buffer)
                    if (n < 0) break
                    if (out.size() < LIMIT) out.write(buffer, 0, n)
                }
            }
        }, "renew-read").apply { isDaemon = true; start() }
        if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
        reader.join(1_000)
        if (reader.isAlive) null else out.toString("UTF-8")
    } catch (_: IOException) {
        null
    }
}
