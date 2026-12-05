package dev.simbridge.link.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/** Follows every SIM and the phone as a whole, for as long as the process lives. All callbacks run on [executor]. */
internal class AndroidCallLines(
    private val context: Context,
    private val executor: Executor,
    private val center: CallCenter,
) : AutoCloseable {
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)
    private val lines = HashMap<Int, LineListener>()
    private var phone: Registration? = null

    /**
     * TelephonyCallback has no number; this deprecated listener is the only public API that gives state and number of
     * one SIM together. The number is empty without READ_CALL_LOG.
     */
    private inner class LineListener(private val subscription: Int) {
        val manager: TelephonyManager = telephony.createForSubscriptionId(subscription)

        @Volatile
        var closed = false

        val listener: PhoneStateListener = OldListeners.make(executor) { state, phoneNumber ->
            if (!closed) center.onLineState(subscription, lineState(state), phoneNumber.orEmpty())
        }
    }

    /** Of the whole phone. */
    private inner class PhoneListener {
        private var first = true

        fun onState(state: Int) {
            // The first one is about the default SIM only; later ones come from Telecom.
            center.onPhoneState(if (first) telecomState() else lineState(state))
            first = false
        }
    }

    private fun interface Registration {
        fun end()
    }

    private fun listen(to: PhoneListener): Registration {
        if (Build.VERSION.SDK_INT < 31) return listenBefore31(to)
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) = to.onState(state)
        }
        telephony.registerTelephonyCallback(executor, callback)
        return Registration { telephony.unregisterTelephonyCallback(callback) }
    }

    @Suppress("DEPRECATION")
    private fun listenBefore31(to: PhoneListener): Registration {
        val listener = OldListeners.make(executor) { state, _ -> to.onState(state) }
        telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        return Registration { telephony.listen(listener, PhoneStateListener.LISTEN_NONE) }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun telecomState(): LineState = try {
        lineState(telephony.callState)
    } catch (_: SecurityException) {
        LineState.IDLE
    }

    /** Call again when SIMs or permissions may have changed. Does nothing without READ_PHONE_STATE. */
    @Synchronized
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun refresh() {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        // A list that could not be read (null) is not an empty one.
        val active = subscriptions.activeSubscriptionInfoList?.map { it.subscriptionId }?.toSet() ?: return
        try {
            if (phone == null) phone = listen(PhoneListener())
            for (gone in lines.keys - active) lines.remove(gone)?.let(::stop)
            for (added in active - lines.keys) {
                lines[added] = LineListener(added).also { it.manager.listen(it.listener, PhoneStateListener.LISTEN_CALL_STATE) }
            }
        } catch (_: UnsupportedOperationException) {
            return // a device without calls
        }
        executor.execute { center.onSubscriptions(active) }
    }

    @Suppress("DEPRECATION")
    private fun stop(listener: LineListener) {
        listener.closed = true
        listener.manager.listen(listener.listener, PhoneStateListener.LISTEN_NONE)
    }

    @Synchronized
    override fun close() {
        phone?.end()
        phone = null
        lines.values.forEach(::stop)
        lines.clear()
        executor.execute { center.onSubscriptions(emptySet()) }
    }
}

/**
 * The deprecated listener of call states. With an executor from Android 10; before that it calls back on the Looper of the thread that made
 * it, so there it is made on a thread of its own and hands every call on to [executor].
 */
@Suppress("DEPRECATION")
internal object OldListeners {
    private val looper: Looper by lazy { HandlerThread("simbridge-phone-state").apply { start() }.looper }

    fun make(executor: Executor, onState: (Int, String?) -> Unit): PhoneStateListener {
        if (Build.VERSION.SDK_INT >= 29) {
            return object : PhoneStateListener(executor) {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) = onState(state, phoneNumber)
            }
        }
        val make = FutureTask<PhoneStateListener> {
            object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) = executor.execute { onState(state, phoneNumber) }
            }
        }
        if (Looper.myLooper() == looper) make.run() else Handler(looper).post(make)
        return make.get()
    }
}
