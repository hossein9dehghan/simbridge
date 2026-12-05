package dev.simbridge.server

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Handler
import android.os.PowerManager
import android.provider.Settings
import dev.simbridge.adb.AdbEndpoint
import dev.simbridge.adb.AdbKeyStore
import dev.simbridge.adb.AdbLog
import dev.simbridge.adb.AdbMdns
import dev.simbridge.adb.AdbSetupState
import dev.simbridge.adb.PairingClient
import dev.simbridge.checkup.AndroidCheckup
import dev.simbridge.link.SimBridgeLink
import java.net.ConnectException
import java.util.concurrent.Executors

/** What [KeyRenewal] needs from Android and from the helper's session. Main thread only. */
internal class RenewWorld(
    private val context: Context,
    private val main: Handler,
    private val prefs: SharedPreferences,
    private val helper: Helper,
) : KeyRenewal.World {
    interface Helper {
        val wanted: Boolean
        val canRenew: Boolean
        val pairedAtMs: Long

        /** Runs on the helper's thread; [then] on the main thread, with the helper's word if it refused. Null: no session, or it broke. */
        fun <T> ask(request: (ClientSession) -> T, then: (T?, String?) -> Unit)
        fun onRenewed()
        fun onChanged()
    }

    private val io = Executors.newSingleThreadExecutor { Thread(it, "adb-renew").apply { isDaemon = true } }
    private val power = context.getSystemService(PowerManager::class.java)

    /** A try must not stop in the middle because the phone falls asleep. */
    private val awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simbridge:renew").apply { setReferenceCounted(false) }

    override var on: Boolean
        get() = prefs.getBoolean(ON, false)
        @SuppressLint("ApplySharedPref") // a "no" must not be lost with the process
        set(value) {
            if (value == on) return
            prefs.edit().putBoolean(ON, value).remove(TRY).remove(FAILED).commit()
            helper.onChanged()
        }
    override var lastTryMs: Long
        get() = prefs.getLong(TRY, 0)
        set(value) = prefs.edit().putLong(TRY, value).apply()

    /** When it worked last, 0: never. */
    val renewedMs get() = prefs.getLong(DONE, 0)
    val failedLast get() = prefs.getBoolean(FAILED, false)

    override val wallMs get() = System.currentTimeMillis()
    override val ready get() = helper.wanted && helper.canRenew
    override val inCall get() = context.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL
    override val pairedAtMs get() = helper.pairedAtMs
    override val expires get() = AndroidCheckup.keyExpires(context)
    override val wirelessOn get() = runCatching { Settings.Global.getInt(context.contentResolver, PhoneWorld.WIRELESS, 0) != 0 }.getOrDefault(false)
    override val screenOn get() = power.isInteractive
    override val pairing get() = AdbSetupState.current.phase == AdbSetupState.Phase.WORKING

    override fun afterScreenOff(action: () -> Unit) {
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    context.unregisterReceiver(this)
                    awake.acquire(SOON_MS + 5_000)
                    main.postDelayed(action, SOON_MS)
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF), // the system only
        )
    }

    /** Somebody takes the phone. Registered while a try runs. */
    private var watch: BroadcastReceiver? = null
    var onScreenOn: () -> Unit = {}

    private fun watchScreen() {
        if (watch != null) return
        watch = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onScreenOn()
        }.also { context.registerReceiver(it, IntentFilter(Intent.ACTION_SCREEN_ON)) } // the system only
    }

    override fun over() {
        watch?.let { runCatching { context.unregisterReceiver(it) } }
        watch = null
        if (awake.isHeld) awake.release()
    }

    override fun phonesPaired(then: (Boolean?) -> Unit) = background({ SimBridgeLink.pairedPhones(context).isNotEmpty() }) { then(it) }

    override fun dialogOpen(then: (Boolean) -> Unit) {
        awake.acquire(AWAKE_MS)
        watchScreen()
        discover(null, LOOK_MS) { found, sure -> then(found != null || !sure) }
    }

    override fun open(then: (RenewTicket?, String?) -> Unit) {
        background({ AdbKeyStore.existing(context)?.adbPublicKeyBase64 }) { key ->
            if (key == null) then(null, RenewEngine.UNKNOWN) else helper.ask({ it.renewOpen(key) }, then)
        }
    }

    override fun find(name: String, then: (AdbEndpoint?) -> Unit) = discover(name, FIND_MS) { found, _ -> then(found) }

    /** The first one on this phone, or null when the time is over; not sure when it could not be looked for. */
    private fun discover(name: String?, ms: Long, then: (AdbEndpoint?, sure: Boolean) -> Unit) {
        var mdns: AdbMdns? = null
        var over = false
        fun end(found: AdbEndpoint?, sure: Boolean = true) {
            if (over) return
            over = true
            mdns?.stop()
            then(found, sure)
        }
        mdns = AdbMdns(context, AdbMdns.PAIRING, { end(it) }, onError = { end(null, sure = false) }, only = name).also { it.start() }
        main.postDelayed({ end(null) }, ms)
    }

    override fun pair(endpoint: AdbEndpoint, password: String, then: (Boolean) -> Unit) = background({
        val key = checkNotNull(AdbKeyStore.existing(context))
        fun at(host: String) = PairingClient(key, log = {}).pairWith(host, endpoint.port, password, AdbKeyStore.deviceLabel())
        try {
            at("127.0.0.1")
        } catch (e: ConnectException) {
            at(endpoint.host.hostAddress ?: throw e)
        }
        true
    }) { then(it == true) }

    override fun close(paired: Boolean, then: (Boolean) -> Unit) {
        helper.ask({ it.renewClose(paired); true }) { ok, _ -> then(ok == true) }
    }

    override fun renewed() {
        AdbLog.i("helper: pairing renewed")
        prefs.edit().putLong(DONE, wallMs).remove(FAILED).apply()
        helper.onRenewed()
    }

    override fun failed() {
        prefs.edit().putBoolean(FAILED, true).apply()
        helper.onChanged()
    }

    override fun later(delayMs: Long, action: () -> Unit) {
        main.postDelayed(action, delayMs)
    }

    private fun <T> background(read: () -> T, then: (T?) -> Unit) {
        io.execute {
            val result = runCatching(read).getOrNull() // an error may quote an address or a key
            main.post { then(result) }
        }
    }

    private companion object {
        const val ON = "renew_on"
        const val TRY = "renew_try"
        const val DONE = "renew_done"
        const val FAILED = "renew_failed"
        const val SOON_MS = 20_000L
        const val LOOK_MS = 4_000L
        const val FIND_MS = 12_000L
        const val AWAKE_MS = 45_000L
    }
}
