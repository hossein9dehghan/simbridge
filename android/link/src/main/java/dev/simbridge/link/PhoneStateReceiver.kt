package dev.simbridge.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/** A call began, changed or ended: be there for it, also if the process had died. The states come from the lines. Not exported. */
class PhoneStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val pending = goAsync()
        SimBridgeLink.onPhoneState(context) { pending.finish() }
    }
}
