package dev.simbridge.link.sms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import dev.simbridge.link.SimBridgeLink

/**
 * A wake-up call only: the message itself is read from the message provider, so that the iPhone gets its row id and
 * messages blocked by the default messaging app are not forwarded.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val pending = goAsync()
        SimBridgeLink.onSmsBroadcast(context) { pending.finish() }
    }
}

/** Sent and delivery results of our own messages. Not exported. */
class SmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val path = intent.data?.schemeSpecificPart?.split('/') ?: return
        val token = path.getOrNull(0)?.toLongOrNull() ?: return
        val part = path.getOrNull(1)?.toIntOrNull() ?: return
        val code = resultCode
        val pending = goAsync()
        when (intent.action) {
            ACTION_SENT -> {
                val error = when (code) {
                    Activity.RESULT_OK -> 0
                    0 -> OutgoingSms.ERROR_GENERIC
                    else -> code
                }
                // Undocumented extra with the row the system stored; absent on some phones.
                val row = intent.getStringExtra("uri")?.substringAfterLast('/')?.toLongOrNull()
                SimBridgeLink.withHub(context, { pending.finish() }) { it.onPartSent(token, part, error, row) }
            }
            ACTION_DELIVERED -> {
                val delivered = deliveredStatus(intent)
                SimBridgeLink.withHub(context, { pending.finish() }) { it.onPartDelivered(token, part, delivered) }
            }
            else -> pending.finish()
        }
    }

    /** TP-Status below 0x20 means the message reached the recipient's phone. */
    private fun deliveredStatus(intent: Intent): Boolean {
        val pdu = intent.getByteArrayExtra("pdu") ?: return false
        val status = try {
            SmsMessage.createFromPdu(pdu, intent.getStringExtra("format"))?.status
        } catch (_: RuntimeException) {
            null
        }
        return status != null && status in 0 until 0x20
    }

    internal companion object {
        const val ACTION_SENT = "dev.simbridge.link.SMS_SENT"
        const val ACTION_DELIVERED = "dev.simbridge.link.SMS_DELIVERED"
    }
}
