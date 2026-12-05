package dev.simbridge.shell

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.function.Supplier

/**
 * Android's TetheringManager (11 and later) as com.android.shell may use it, for one [type] of sharing. Asks for no exemption from the
 * carrier's check.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal class ShellTethering(private val type: Int, private val executor: Executor) {
    private val context: Context get() = FakeContext.instance
    private val managerClass: Class<*> by lazy { Class.forName(MANAGER) }

    /** Android 16 checks that the package belongs to our UID, and the system's own object says "android". */
    private val own: Any by lazy {
        val service = Supplier { Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, SERVICE) as IBinder? }
        managerClass.getConstructor(Context::class.java, Supplier::class.java).newInstance(context, service)
    }
    private val system: Any by lazy { context.getSystemService(SERVICE) ?: throw NoSuchMethodException(SERVICE) }

    val ways = 2

    private fun manager(way: Int): Any = if (way == 0) own else system

    fun start(way: Int, ui: Boolean, result: (Int) -> Unit) {
        val builder = Class.forName("$MANAGER\$TetheringRequest\$Builder")
        val request = builder.getConstructor(Int::class.java).newInstance(type)
            .also { builder.getMethod("setShouldShowEntitlementUi", Boolean::class.java).invoke(it, ui) }
            .let { builder.getMethod("build").invoke(it) }
        val callback = proxy("StartTetheringCallback") { method, args ->
            when (method.name) {
                "onTetheringStarted" -> result(0)
                "onTetheringFailed" -> result((args.firstOrNull() as? Int) ?: UNKNOWN_ERROR)
            }
        }
        managerClass.getMethod("startTethering", Class.forName("$MANAGER\$TetheringRequest"), Executor::class.java, Class.forName("$MANAGER\$StartTetheringCallback"))
            .invoke(manager(way), request, executor, callback)
    }

    fun stop(way: Int) {
        managerClass.getMethod("stopTethering", Int::class.java).invoke(manager(way), type)
    }

    /** What Android tells by itself. Throws when it does not. */
    fun listen(onCall: (Method, Array<Any?>) -> Unit) {
        val callback = proxy("TetheringEventCallback", onCall)
        managerClass.getMethod("registerTetheringEventCallback", Executor::class.java, Class.forName("$MANAGER\$TetheringEventCallback")).invoke(own, executor, callback)
    }

    /** The patterns of the interfaces that this phone shares over Bluetooth with. Throws when Android does not say. */
    fun bluetoothInterfaces(): List<String> = (managerClass.getMethod("getTetherableBluetoothRegexs").invoke(own) as Array<*>).map { it.toString() }

    private fun proxy(name: String, onCall: (Method, Array<Any?>) -> Unit): Any {
        val type = Class.forName("$MANAGER\$$name")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type), Handler(onCall))
    }

    /** Callbacks of Android: their results are not used, and they are also keys of maps. */
    class Handler(private val onCall: (Method, Array<Any?>) -> Unit) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? {
            when (method.name) {
                "hashCode" -> return System.identityHashCode(proxy)
                "equals" -> return proxy === args?.firstOrNull()
                "toString" -> return "simbridge"
            }
            onCall(method, args ?: emptyArray())
            return null
        }
    }

    private companion object {
        const val MANAGER = "android.net.TetheringManager"
        const val SERVICE = "tethering"
        const val UNKNOWN_ERROR = 5
    }
}
