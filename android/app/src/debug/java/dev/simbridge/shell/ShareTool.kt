package dev.simbridge.shell

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.server.NetworkModes
import dev.simbridge.server.ShareReport
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Internet sharing from the command line. share-probe reads and changes nothing; share-on and share-off are for a test with
 * the user beside the phone. Prints neither the hotspot's name nor its password.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object ShareTool {
    private val context get() = FakeContext.instance

    fun main(mode: String, args: Array<String>): Nothing {
        when (mode) {
            "share-probe" -> probe()
            "share-on" -> switch(on = true, "--yes" in args, "--bluetooth" in args)
            "share-off" -> switch(on = false, "--yes" in args, "--bluetooth" in args)
            else -> Log.i("modes: share-probe | share-on [--bluetooth] --yes | share-off [--bluetooth] --yes")
        }
        exitProcess(2)
    }

    private fun say(name: String, value: () -> Any?) = Log.i("$name: ${runCatching(value).getOrElse { "(${(it.cause ?: it).javaClass.simpleName})" }}")

    private fun probe(): Nothing {
        Log.i("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), uid ${Process.myUid()}. Nothing is changed.")
        for (p in listOf(
            "TETHER_PRIVILEGED", "NETWORK_SETTINGS", "WRITE_SETTINGS", "OVERRIDE_WIFI_CONFIG", "READ_WIFI_CREDENTIAL", "ACCESS_WIFI_STATE", "ACCESS_NETWORK_STATE",
        )) say("permission $p") { context.checkPermission("android.permission.$p", Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED }
        val manager = Class.forName("android.net.TetheringManager")
        for (name in listOf("startTethering", "stopTethering", "registerTetheringEventCallback", "requestLatestTetheringEntitlementResult")) {
            say("TetheringManager.$name") { manager.methods.filter { it.name == name }.joinToString { m -> m.parameterTypes.joinToString(", ", "(", ")") { it.simpleName } }.ifEmpty { "missing" } }
        }
        say("TetheringManager constructor") { manager.constructors.joinToString { c -> c.parameterTypes.joinToString(", ", "(", ")") { it.simpleName } } }
        say("TetheringRequest builder") { Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder").methods.map { it.name }.filter { it.startsWith("set") }.sorted() }
        for (name in listOf("getWifiApState", "getSoftApConfiguration", "registerSoftApCallback", "isStaApConcurrencySupported")) {
            say("WifiManager.$name") { WifiManager::class.java.methods.any { it.name == name } }
        }

        val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "sharing").apply { isDaemon = true } }
        val device = ShellSharing(executor)
        val listened = executor.submit<List<String>> { device.listen() }
        runCatching { listened.get(5, TimeUnit.SECONDS) }.getOrDefault(listOf("events: no answer")).forEach { Log.i(it) }
        Thread.sleep(2_000) // what they tell at the beginning
        say("hotspot now") { device.ap() }
        say("tethering supported") { device.supported() ?: "not told" }
        say("configuration readable") {
            val n = device.network() ?: return@say "no"
            "yes: security type ${n.security}, name ${n.ssid.toByteArray().size} bytes, password ${n.passphrase.length} characters"
        }
        val bluetooth = ShellBluetoothSharing(executor)
        executor.submit { bluetooth.listen() }
        Thread.sleep(1_000)
        say("Bluetooth: interfaces that can be shared") { ShellTethering(2, executor).bluetoothInterfaces() }
        say("Bluetooth: supported, shared now") { listOf(bluetooth.supported(), bluetooth.ap()) }
        say("Bluetooth: what its report says about sharing") { ShellControls.bluetoothDump().lines().map { it.trim() }.filter { it.startsWith("mTether", true) || it.startsWith("mIsTether", true) || it.startsWith("mPanIfName") } }
        for (control in ControlsPort.NETWORK_MODES) {
            say("$control: choice, options") { ShellControls.network(control)?.let { n -> "${NetworkModes.of(n)}, allowed ${n.allowed.toString(2)}, supported ${n.supported.toString(2)}" } ?: "no SIM, or not told" }
            say("$control: in service") { ShellControls.inService(control) ?: "not told" }
        }
        say("clients") { device.clients() ?: "not told" }
        say("frequency") { device.frequencyMhz() }
        say("hotspot and Wi-Fi at the same time") { Build.VERSION.SDK_INT >= 30 && context.getSystemService(WifiManager::class.java).isStaApConcurrencySupported }
        say("not allowed to the user (no_config_tethering)") { context.getSystemService(UserManager::class.java).hasUserRestriction(UserManager.DISALLOW_CONFIG_TETHERING) }
        say("carrier's check, as remembered by Android (0 = fine or not needed, 13 = never asked)") { entitlement(manager) }
        say("internet over") { transports() }
        say("USB debugging, Wireless debugging") { listOf(Settings.Global.ADB_ENABLED, "adb_wifi_enabled").map(::setting) }
        exitProcess(0)
    }

    /** With false it only reads: no question on the screen and nothing sent to the carrier (EntitlementManager). */
    private fun entitlement(manager: Class<*>): Any {
        val type = Class.forName("android.net.TetheringManager\$OnTetheringEntitlementResultListener")
        val answered = CountDownLatch(1)
        var value: Any = "no answer"
        val listener = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "simbridge"
                else -> {
                    value = args?.firstOrNull() ?: "none"
                    answered.countDown()
                    null
                }
            }
        }
        val service = java.util.function.Supplier { Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "tethering") as android.os.IBinder? }
        val own = manager.getConstructor(android.content.Context::class.java, java.util.function.Supplier::class.java).newInstance(context, service)
        manager.getMethod("requestLatestTetheringEntitlementResult", Int::class.java, Boolean::class.java, Executor::class.java, type)
            .invoke(own, 0, false, Executor { it.run() }, listener)
        answered.await(3, TimeUnit.SECONDS)
        return value
    }

    private fun setting(name: String): Any = runCatching {
        val p = ProcessBuilder("/system/bin/settings", "get", "global", name).redirectErrorStream(true).start()
        p.outputStream.close()
        p.inputStream.bufferedReader().readText().trim()
    }.getOrDefault("?")

    private fun transports(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val c = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "nothing"
        return listOfNotNull(
            "Wi-Fi".takeIf { c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }, "mobile".takeIf { c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) },
            "VPN".takeIf { c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) },
        ).joinToString().ifEmpty { "something else" }
    }

    private fun switch(on: Boolean, sure: Boolean, bluetooth: Boolean): Nothing {
        val both = runCatching { Build.VERSION.SDK_INT >= 30 && context.getSystemService(WifiManager::class.java).isStaApConcurrencySupported }.getOrDefault(false)
        if (bluetooth && on) Log.i("This shares this phone's internet over Bluetooth. A connection of SimBridge over Bluetooth may end for a moment.")
        if (on && !bluetooth) {
            Log.i("This turns on this phone's hotspot, with the name and password set in Android. It uses the battery and mobile data.")
            if (!both) Log.i("This phone's Wi-Fi goes off meanwhile. adb over Wi-Fi ends, and with USB debugging off so does the shell server.")
        }
        if (!sure) {
            Log.i("Nothing was done. Add --yes to do it.")
            exitProcess(3)
        }
        val engine = if (bluetooth) ShellBluetoothSharing.engine else ShellSharing.engine { lines -> lines.forEach { Log.i(it) } }
        val began = System.nanoTime()
        fun seconds() = "%.1f s".format((System.nanoTime() - began) / 1e9)
        engine.report()
        Thread.sleep(700)
        val before = engine.report().state
        Log.i("before: $before")
        if (on) engine.on(ui = true) else engine.off()
        var last = before
        while (true) {
            val report = engine.report()
            if (report.state != last) Log.i("${seconds()}: ${report.state}" + if (report.state == ShareReport.State.FAILED) " ${report.failure} ${report.code}" else "")
            last = report.state
            if (last !in listOf(ShareReport.State.STARTING, ShareReport.State.STOPPING, ShareReport.State.UNKNOWN)) break
            Thread.sleep(200)
        }
        engine.trace.toList().forEach { Log.i(it) }
        val done = last == if (on) ShareReport.State.ON else ShareReport.State.OFF
        val report = engine.report()
        Log.i("now: $last, ${report.frequencyMhz} MHz, configuration readable: ${report.network != null}")
        exitProcess(if (done) 0 else 1)
    }
}
