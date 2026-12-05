package dev.simbridge.server

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.simbridge.adb.AdbConnection
import dev.simbridge.adb.AdbEndpoint
import dev.simbridge.adb.AdbKeyStore
import dev.simbridge.adb.AdbLog
import dev.simbridge.adb.AdbMdns
import dev.simbridge.adb.ShellServerCommand
import java.io.IOException
import java.net.ConnectException

/**
 * Starts the server through this phone's own adbd (paired before). Main thread only; one attempt,
 * one callback.
 */
internal class AdbServerStarter(
    private val context: Context,
    private val replace: Boolean,
    private val onLaunched: (Supervisor.Launched) -> Unit,
    private val onFailed: (message: String, needsUser: Boolean) -> Unit,
    /** Not while there is a call: the one that runs stays then. */
    private val whenIdle: Boolean = false,
) {
    private val main = Handler(Looper.getMainLooper())
    private var mdns: AdbMdns? = null
    private var done = false
    private var connecting = false
    @Volatile private var connection: AdbConnection? = null

    private val timeout = Runnable { fail("Wireless debugging was not found. Is it on, and is Wi-Fi connected?", needsUser = false) }

    fun start() {
        main.postDelayed(timeout, DISCOVERY_MS)
        mdns = AdbMdns(context, AdbMdns.CONNECT, ::onEndpoint) { fail(it, needsUser = false) }.also { it.start() }
    }

    fun cancel() {
        if (done) return
        finish()
        connection?.let { c -> Thread { runCatching { c.close() } }.start() } // closing TLS may block
    }

    private fun onEndpoint(endpoint: AdbEndpoint) {
        if (done || connecting) return
        connecting = true
        main.removeCallbacks(timeout)
        Thread({
            val result = runCatching { launch(endpoint) }
            main.post { onResult(result) }
        }, "adb-start").start()
    }

    private fun launch(endpoint: AdbEndpoint): String {
        val key = AdbKeyStore.existing(context) ?: throw AdbConnection.NotPairedException(IOException("no key"))
        val adb = try {
            AdbConnection.connect("127.0.0.1", endpoint.port, key)
        } catch (e: ConnectException) {
            AdbConnection.connect(endpoint.host.hostAddress ?: throw e, endpoint.port, key)
        }
        connection = adb
        return adb.use {
            if (done) throw IOException("cancelled")
            val out = StringBuilder()
            it.shell(ShellServerCommand.server(context.applicationInfo.sourceDir, replace, whenIdle), SHELL_MS) { text ->
                out.append(text.take(MAX_OUTPUT - out.length))
            }
            out.toString()
        }
    }

    private fun onResult(result: Result<String>) {
        if (done) return
        result.onSuccess { output ->
            // Only a hint: adbd is not authenticated. What counts is the attach call from UID 2000.
            when {
                output.lineSequence().any { it.startsWith(ShellServerCommand.STARTED) } -> finish { onLaunched(Supervisor.Launched.STARTED) }
                output.lineSequence().any { it.startsWith(ShellServerCommand.ALREADY_RUNNING) } -> finish { onLaunched(Supervisor.Launched.ALREADY_RUNNING) }
                else -> fail("The server did not start.", needsUser = false)
            }
        }.onFailure { e ->
            AdbLog.e("server start failed", e)
            when (e) {
                is AdbConnection.NotPairedException -> fail("adbd does not know this app. Pair first.", needsUser = true)
                else -> fail("Could not start the server: ${e.message ?: e.javaClass.simpleName}.", needsUser = false)
            }
        }
    }

    private fun fail(message: String, needsUser: Boolean) {
        if (!done) finish { onFailed(message, needsUser) }
    }

    private fun finish(then: () -> Unit = {}) {
        done = true
        main.removeCallbacks(timeout)
        mdns?.stop()
        mdns = null
        then()
    }

    private companion object {
        const val DISCOVERY_MS = 30_000L
        const val SHELL_MS = 30_000
        const val MAX_OUTPUT = 16 * 1024
    }
}
