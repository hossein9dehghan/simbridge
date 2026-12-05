package dev.simbridge.shell

import android.annotation.SuppressLint
import android.os.SystemClock
import dev.simbridge.server.ControlCommands
import dev.simbridge.server.PanState
import dev.simbridge.server.ShareDevice
import dev.simbridge.server.ShareEngine
import dev.simbridge.server.ShareNet
import dev.simbridge.server.ShareNetwork
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [ShareDevice] over Bluetooth (PAN), switched by Android's TetheringManager as the hotspot is. Bluetooth's own profile object is out of
 * reach of this process: it would have to bind to a service, which Android allows apps only. Logs nothing.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal class ShellBluetoothSharing(executor: Executor) : ShareDevice {
    private val tethering = ShellTethering(BLUETOOTH, executor)
    private val state = PanState(ControlCommands::bluetoothOn).apply { told = if (told()) true else null }

    @Volatile private var supported: Boolean? = null
    @Volatile private var clients: Int? = null
    private var dump: String? = null
    private var dumpMs = Long.MIN_VALUE / 2

    override val ways = tethering.ways

    override fun start(way: Int, ui: Boolean, result: (Int) -> Unit) = tethering.start(way, ui) { code ->
        if (code == 0) tell(true)
        result(code)
    }

    private fun tell(on: Boolean?) {
        state.told = on
        runCatching { if (on == true) toldFile.writeText(AudioGuardMain.bootId()) else toldFile.delete() }
    }

    /** By an earlier process, in this start of the phone. */
    private fun told() = runCatching { toldFile.readText() == AudioGuardMain.bootId() }.getOrDefault(false)

    override fun stop(way: Int) {
        tethering.stop(way)
        tell(false)
        dumpMs = Long.MIN_VALUE / 2
    }

    override fun ap(): ShareDevice.Ap {
        val now = SystemClock.elapsedRealtime()
        if (now - dumpMs >= DUMP_MS) {
            dump = runCatching { ShellControls.bluetoothDump() }.getOrNull()
            dumpMs = now
        }
        val was = state.told
        return state.read(dump).also { if (was == true && state.told == null) tell(null) } // Bluetooth went off
    }

    override fun supported(): Boolean? = runCatching { tethering.bluetoothInterfaces().isNotEmpty() }.getOrNull()?.let { it && supported != false } ?: supported
    override fun network(): ShareNetwork? = null
    override fun clients() = clients
    override fun frequencyMhz() = 0

    /** May be missing, and then it is told later or not at all. */
    fun listen() {
        runCatching { tethering.listen { method, args -> onEvent(method.name, args.firstOrNull()) } }
    }

    private fun onEvent(name: String, value: Any?) {
        when (name) {
            "onTetheringSupported" -> supported = value as? Boolean ?: supported
            // Names in one of them, objects with a type in the other, newer one.
            "onTetheredInterfacesChanged" -> {
                val was = state.shared
                state.shared = (value as? Iterable<*>).orEmpty().any { if (it is String) INTERFACE.matches(it) else type(it, "getType") == BLUETOOTH }
                if (was && !state.shared) clients = 0
            }
            "onClientsChanged" -> clients = (value as? Iterable<*>).orEmpty().count { type(it, "getTetheringType") == BLUETOOTH }
        }
    }

    private fun type(of: Any?, getter: String) = runCatching { of!!.javaClass.getMethod(getter).invoke(of) as Int }.getOrNull()

    private fun Iterable<*>?.orEmpty(): Iterable<*> = this ?: emptyList<Any>()

    private object Net : ShareNet {
        override fun save(untilMs: Long?) {
            if (untilMs == null) file.delete() else file.writeText("$untilMs ${AudioGuardMain.bootId()}\n")
        }

        override fun load(): Long? = runCatching {
            val (until, boot) = file.readText().trim().split(' ')
            if (boot == AudioGuardMain.bootId()) return until.toLong()
            file.delete() // it ended with the restart
            null
        }.getOrNull()

        override fun hold(ms: Long) = ShellControls.hold(ms)
        override fun phoneCall() = ShellControls.phoneCall()
    }

    companion object {
        private const val BLUETOOTH = 2
        private const val DUMP_MS = 1_000L
        private val INTERFACE = Regex("(bt-pan|bnep[0-9]*)")
        private val file = File("/data/local/tmp/simbridge-bluetooth")
        private val toldFile = File("/data/local/tmp/simbridge-bluetooth-on")

        /** With its own thread. Nothing of Android is touched before the first question. */
        val engine: ShareEngine by lazy {
            val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, "bluetooth-sharing").apply { isDaemon = true } }
            val device = ShellBluetoothSharing(thread)
            thread.execute(device::listen)
            ShareEngine(
                device, later = { ms, action -> thread.schedule({ runCatching(action) }, ms, TimeUnit.MILLISECONDS) }, nowMs = SystemClock::elapsedRealtime,
                net = Net, explain = ShareEngine.Companion::bluetoothFailureOf,
            ).also { if (file.exists()) it.recover() }
        }

        /** An earlier server left something that nobody has proven. */
        fun recover() {
            if (file.exists()) engine
        }

        /** The user stops the server, or the app is gone. */
        fun end() {
            if (file.exists()) engine.end()
        }
    }
}
