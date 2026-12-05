package dev.simbridge.link.device

import android.content.Context
import android.telephony.SubscriptionManager

/** SIMs that come and go. On Android 10 the listener belongs to the thread that makes it, which needs a looper: so it is the main thread everywhere. */
internal class SimChanges(private val context: Context, private val onChanged: () -> Unit) : AutoCloseable {
    private val manager = context.getSystemService(SubscriptionManager::class.java)
    private var listener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var closed = false

    /** Again after a permission was given. */
    fun observe() = dev.simbridge.link.OldAndroid.mainExecutor(context).execute {
        if (closed || listener != null) return@execute
        val fresh = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() = onChanged()
        }
        try {
            @Suppress("DEPRECATION")
            manager.addOnSubscriptionsChangedListener(fresh)
            listener = fresh
        } catch (_: SecurityException) {
            // No READ_PHONE_STATE yet, on systems that ask for it.
        }
    }

    override fun close() = dev.simbridge.link.OldAndroid.mainExecutor(context).execute {
        closed = true
        listener?.let(manager::removeOnSubscriptionsChangedListener)
        listener = null
    }
}
