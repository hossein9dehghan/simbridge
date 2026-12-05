package dev.simbridge.adb

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.simbridge.MainActivity
import dev.simbridge.server.ServerLink
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Sets up Wireless debugging from the phone itself:
 *
 *  - pair: wait for our own adbd's pairing service (mDNS), ask for the 6-digit code in a
 *    notification (the Settings dialog that shows it must stay open), pair, then go on with
 *  - start: wait for adbd's connect service, connect with the paired key, and run
 *    `ShellMain info` as the shell UID.
 *
 * Not exported. The code is only ever passed from the notification to [PairingClient].
 */
class AdbSetupService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    private var pairingMdns: AdbMdns? = null
    private var connectMdns: AdbMdns? = null
    private var pairingEndpoint: AdbEndpoint? = null
    private var lastStartId = 0
    private var busy = false
    private var destroyed = false
    @Volatile private var connection: AdbConnection? = null

    private val timeout = Runnable { fail(timeoutMessage) }
    private var timeoutMessage = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Setup status", NotificationManager.IMPORTANCE_LOW),
        )
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_CODE, "Pairing code", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Asks for the Wireless debugging pairing code"
            },
        )
    }

    @SuppressLint("ForegroundServiceType") // a false alarm: the manifest has the type (LinkUiTest)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        try {
            dev.simbridge.link.OldAndroid.startForeground(this, ID_STATUS, statusNotification(AdbSetupState.current.message), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: RuntimeException) { // not allowed from the background, or a missing permission
            AdbLog.e("cannot become a foreground service", e)
            fail("Android did not allow the setup service to start. Open the app and try again.")
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PAIR -> startPairing()
            ACTION_CODE -> onCode(RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE))
            ACTION_START -> startServer()
            else -> stopNow("Stopped.")
        }
        return START_NOT_STICKY // never redeliver: the intent may carry a pairing code
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        stopDiscovery()
        connection?.let { c -> Thread { runCatching { c.close() } }.start() } // closing TLS may block
        worker.shutdownNow()
        if (AdbSetupState.current.phase == AdbSetupState.Phase.WORKING) {
            AdbSetupState.set(AdbSetupState.Phase.IDLE, "Stopped.")
        }
        super.onDestroy()
    }

    // --- Pairing ---

    private fun startPairing() {
        if (busy) return
        stopDiscovery()
        working("Waiting for the pairing dialog: Developer options › Wireless debugging › Pair device with pairing code.")
        armPairingTimeout()
        pairingMdns = AdbMdns(
            this,
            AdbMdns.PAIRING,
            onEndpoint = { endpoint ->
                pairingEndpoint = endpoint
                if (!busy) {
                    working("Pairing dialog found. Enter its code in the notification.")
                    askForCode("Enter the 6-digit code shown in Settings. Keep that dialog open.")
                }
            },
            onError = ::fail,
        ).also { it.start() }
    }

    private fun onCode(input: CharSequence?) {
        if (busy) return
        val endpoint = pairingEndpoint
        if (endpoint == null) { // the service was restarted by a stale notification
            notifications.cancel(ID_CODE)
            startPairing()
            return
        }
        val code = PairingCode.parse(input)
        if (code == null) {
            askForCode("The code must be exactly 6 digits. Try again.")
            return
        }
        busy = true
        main.removeCallbacks(timeout) // PairingClient has its own, shorter timeouts
        working("Pairing…")
        notifications.cancel(ID_CODE)
        worker.execute {
            val result = runCatching {
                val key = AdbKeyStore.get(this)
                onFirstReachable(endpoint) { host ->
                    PairingClient(key).pair(host, endpoint.port, code, AdbKeyStore.deviceLabel())
                }
            }
            main.post { if (!destroyed) onPairingResult(endpoint, result.exceptionOrNull()) }
        }
    }

    private fun onPairingResult(used: AdbEndpoint, error: Throwable?) {
        busy = false
        if (error == null) {
            AdbLog.i("pairing: done")
            ServerLink.get(this).notePairing()
            startServer()
            return
        }
        AdbLog.e("pairing failed", error)
        armPairingTimeout()
        when (error) {
            // adbd keeps the dialog, its port and its code through (currently 20) wrong tries.
            is PairingClient.WrongCodeException -> {
                val message = "The code was not accepted. Check it and try again, with the dialog still open."
                working(message)
                askForCode(message)
            }
            is ConnectException -> {
                if (pairingEndpoint == used) pairingEndpoint = null
                val message = "The pairing dialog is closed. Open it again for a new code."
                working(message)
                if (pairingEndpoint != null) askForCode("The dialog changed. Enter its new code.")
            }
            else -> {
                val message = "Pairing failed: ${error.message ?: error.javaClass.simpleName}."
                working(message)
                askForCode("$message Try again.")
            }
        }
    }

    // --- Connecting ---

    private fun startServer() {
        if (busy) return
        stopDiscovery()
        working("Looking for this phone's Wireless debugging port…")
        armTimeout(CONNECT_TIMEOUT_MS, "Wireless debugging was not found. Is it on, and is Wi-Fi connected?")
        connectMdns = AdbMdns(
            this,
            AdbMdns.CONNECT,
            onEndpoint = { if (!busy) connect(it) },
            onError = ::fail,
        ).also { it.start() }
    }

    private fun connect(endpoint: AdbEndpoint) {
        busy = true
        main.removeCallbacks(timeout)
        working("Connecting to adbd…")
        worker.execute {
            val result = runCatching { runShellInfo(endpoint) }
            main.post { if (!destroyed) onShellResult(result) }
        }
    }

    private fun runShellInfo(endpoint: AdbEndpoint): String {
        val key = AdbKeyStore.existing(this) ?: throw AdbConnection.NotPairedException(IOException("no key"))
        val adb = onFirstReachable(endpoint) { host -> AdbConnection.connect(host, endpoint.port, key) }
        connection = adb
        return adb.use {
            if (destroyed) throw IOException("stopped")
            main.post { if (!destroyed) working("Starting the shell server…") }
            val output = StringBuilder()
            it.shell(ShellServerCommand.info(applicationInfo.sourceDir), SHELL_TIMEOUT_MS) { text ->
                output.append(text.take(MAX_OUTPUT - output.length))
            }
            output.toString()
        }
    }

    private fun onShellResult(result: Result<String>) {
        busy = false
        result.onSuccess { output ->
            if (ShellServerCommand.ranAsShell(output)) {
                AdbLog.i("shell server ran as UID 2000")
                ServerLink.get(this).onPaired()
                finish(AdbSetupState.Phase.DONE, "Success: the shell server ran as UID 2000.", output)
            } else {
                AdbLog.e("shell server output has no UID 2000")
                finish(AdbSetupState.Phase.FAILED, "Connected, but ShellMain did not report UID 2000.", output)
            }
        }.onFailure { e ->
            AdbLog.e("connecting failed", e)
            fail(
                when (e) {
                    is AdbConnection.NotPairedException -> "adbd does not know this app. Press Pair first."
                    else -> "Could not start the shell server: ${e.message ?: e.javaClass.simpleName}"
                },
            )
        }
    }

    // --- Common ---

    /** Loopback first: it needs no local-network permission and never leaves the phone. */
    private fun <T> onFirstReachable(endpoint: AdbEndpoint, action: (host: String) -> T): T = try {
        action(LOOPBACK)
    } catch (e: ConnectException) {
        action(endpoint.host.requireHostAddress())
    }

    private fun InetAddress.requireHostAddress() = hostAddress ?: throw IOException("address without text form")

    private fun working(message: String) {
        AdbSetupState.set(AdbSetupState.Phase.WORKING, message)
        notifications.notify(ID_STATUS, statusNotification(message))
    }

    private fun fail(message: String) = finish(AdbSetupState.Phase.FAILED, message)

    private fun stopNow(message: String) = finish(AdbSetupState.Phase.IDLE, message)

    private fun finish(phase: AdbSetupState.Phase, message: String, output: String = "") {
        AdbSetupState.set(phase, message, output)
        stopDiscovery()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (phase != AdbSetupState.Phase.IDLE) {
            notifications.notify(ID_RESULT, resultNotification(message))
        }
        stopSelf(lastStartId) // not if another start is already on its way
    }

    private fun armPairingTimeout() =
        armTimeout(PAIRING_TIMEOUT_MS, "Pairing was not finished. Keep the pairing dialog open and press Pair again.")

    private fun armTimeout(delayMs: Long, message: String) {
        main.removeCallbacks(timeout)
        timeoutMessage = message
        main.postDelayed(timeout, delayMs)
    }

    private fun stopDiscovery() {
        main.removeCallbacks(timeout)
        pairingMdns?.stop()
        pairingMdns = null
        pairingEndpoint = null
        connectMdns?.stop()
        connectMdns = null
        notifications.cancel(ID_CODE)
    }

    // --- Notifications ---

    private fun base(channel: String, title: String, text: String) = Notification.Builder(this, channel)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setLocalOnly(true)

    private fun statusNotification(text: String): Notification = base(CHANNEL_STATUS, "SimBridge setup", text)
        .setOngoing(true)
        .setContentIntent(openApp())
        .addAction(
            Notification.Action.Builder(
                null as Icon?,
                "Stop",
                PendingIntent.getService(this, REQUEST_STOP, serviceIntent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
            ).build(),
        )
        .build()

    private fun resultNotification(text: String): Notification = base(CHANNEL_STATUS, "SimBridge setup", text)
        .setAutoCancel(true)
        .setContentIntent(openApp())
        .build()

    private fun askForCode(text: String) {
        // Mutable, because the system adds the typed text; explicit, so it can only reach this service.
        val reply = PendingIntent.getForegroundService(
            this,
            REQUEST_CODE,
            serviceIntent(this, ACTION_CODE),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = Notification.Action.Builder(null as Icon?, "Enter code", reply)
            .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6-digit code").build())
            .setAllowGeneratedReplies(false)
            .apply { if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }
            .build()
        notifications.notify(
            ID_CODE,
            base(CHANNEL_CODE, "Wireless debugging code", text).addAction(action).build(),
        )
    }

    private fun openApp() = PendingIntent.getActivity(
        this,
        REQUEST_OPEN,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val ACTION_PAIR = "dev.simbridge.adb.PAIR"
        private const val ACTION_CODE = "dev.simbridge.adb.CODE"
        private const val ACTION_START = "dev.simbridge.adb.START"
        private const val ACTION_STOP = "dev.simbridge.adb.STOP"
        private const val KEY_CODE = "code"

        private const val CHANNEL_STATUS = "adb_setup"
        internal const val CHANNEL_CODE = "adb_pairing_code"
        private const val ID_STATUS = 1
        private const val ID_CODE = 2
        private const val ID_RESULT = 3
        private const val REQUEST_STOP = 1
        private const val REQUEST_CODE = 2
        private const val REQUEST_OPEN = 3

        private const val LOOPBACK = "127.0.0.1"
        private const val PAIRING_TIMEOUT_MS = 10 * 60_000L
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val SHELL_TIMEOUT_MS = 30_000
        private const val MAX_OUTPUT = 64 * 1024

        private fun serviceIntent(context: Context, action: String) =
            Intent(context, AdbSetupService::class.java).setAction(action)

        /** The following must be called while the app is visible. */
        fun pair(context: Context) {
            context.startForegroundService(serviceIntent(context, ACTION_PAIR))
        }

        fun startServer(context: Context) {
            context.startForegroundService(serviceIntent(context, ACTION_START))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AdbSetupService::class.java))
            AdbSetupState.set(AdbSetupState.Phase.IDLE, "Stopped.") // also clears an old result
        }
    }
}
