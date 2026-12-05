package dev.simbridge.link.sms

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager

/** SmsManager. The system stores what we send in the message provider, as for every app that is not the default one. */
internal class AndroidSmsSender(private val context: Context) : SmsSender {
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)

    override fun resolveSubscription(subscriptionId: Int): Int? {
        val id = if (subscriptionId != 0) subscriptionId else SubscriptionManager.getDefaultSmsSubscriptionId()
        if (!dev.simbridge.link.OldAndroid.validSubscription(id)) return null
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("READ_PHONE_STATE")
        }
        return id.takeIf { subscriptions.getActiveSubscriptionInfo(it) != null }
    }

    override fun partCount(subscriptionId: Int, body: String): Int = manager(subscriptionId).divideMessage(body).size

    override fun send(token: Long, subscriptionId: Int, address: String, body: String) {
        val manager = manager(subscriptionId)
        val parts = manager.divideMessage(body)
        val sent = ArrayList<PendingIntent>(parts.size)
        val delivered = ArrayList<PendingIntent>(parts.size)
        for (i in parts.indices) {
            sent += result(SmsResultReceiver.ACTION_SENT, token, i, PendingIntent.FLAG_ONE_SHOT)
            delivered += result(SmsResultReceiver.ACTION_DELIVERED, token, i, 0) // pending reports may come first
        }
        manager.sendMultipartTextMessage(address, null, parts, sent, delivered)
    }

    @Suppress("DEPRECATION")
    private fun manager(subscriptionId: Int): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java).createForSubscriptionId(subscriptionId)
        else SmsManager.getSmsManagerForSubscriptionId(subscriptionId)

    /** Mutable because telephony adds the result extras; explicit, and given only to telephony. */
    private fun result(action: String, token: Long, part: Int, flags: Int): PendingIntent {
        val intent = Intent(context, SmsResultReceiver::class.java).setAction(action).setData(Uri.parse("simbridge-sms:$token/$part"))
        return PendingIntent.getBroadcast(context, 0, intent, flags or PendingIntent.FLAG_MUTABLE)
    }
}
