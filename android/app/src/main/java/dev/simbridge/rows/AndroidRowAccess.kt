package dev.simbridge.rows

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.server.ServerLink

/** [RowAccess] on the real phone. Logs nothing. */
internal class AndroidRowAccess private constructor(private val context: Context) : RowAccess.World {
    private val main = Handler(Looper.getMainLooper())
    private val server = ServerLink.get(context)
    private val prefs = context.getSharedPreferences("rows", Context.MODE_PRIVATE)
    private val listeners = LinkedHashSet<() -> Unit>()

    /** For the iPhones, set once by the app. Any thread. */
    @Volatile var onChanged: () -> Unit = {}

    val access = RowAccess(this)

    private fun start() {
        var was = false
        server.listen {
            val now = helper
            if (now != was) {
                was = now
                access.onHint()
            }
        }
    }

    /** Main thread. */
    fun listen(listener: () -> Unit) {
        listeners += listener
    }

    fun unlisten(listener: () -> Unit) {
        listeners -= listener
    }

    override var messagesWanted by Switch("messages")
    override var callsWanted by Switch("calls")
    override var given by Switch("given")

    private inner class Switch(private val name: String) {
        operator fun getValue(of: Any?, property: Any?): Boolean = prefs.getBoolean(name, false)
        operator fun setValue(of: Any?, property: Any?, value: Boolean) {
            prefs.edit().putBoolean(name, value).commit() // a switch must not be lost with the process
        }
    }

    override val helper: Boolean get() = server.canAllowMessages
    override val mayWrite: Boolean get() = SimBridgeLink.mayWriteMessages(context)
    override val mayWriteCalls: Boolean get() = context.checkSelfPermission(Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    override fun allow(on: Boolean, then: (Boolean?) -> Unit) = server.allowMessages(on, then)

    override fun changed() {
        onChanged()
        main.post { listeners.toList().forEach { it() } }
    }

    companion object {
        @Volatile private var instance: AndroidRowAccess? = null

        /** Main thread for the first time. */
        fun get(context: Context): AndroidRowAccess = instance ?: synchronized(this) {
            instance ?: AndroidRowAccess(context.applicationContext).also {
                instance = it
                it.start()
            }
        }
    }
}
