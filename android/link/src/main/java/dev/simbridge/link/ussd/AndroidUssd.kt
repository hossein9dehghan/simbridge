package dev.simbridge.link.ussd

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/** TelephonyManager.sendUssdRequest, which gives one answer and no way to reply to it. */
internal class AndroidUssd(
    private val context: Context,
    /** Runs an action on the desk's thread. */
    private val onDesk: (Runnable) -> Unit,
) : UssdPort {
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)

    override val available: Boolean get() = telephony != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    private fun require(permission: String) {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) throw SecurityException(permission)
    }

    @SuppressLint("MissingPermission") // checked
    override fun resolveSubscription(subscriptionId: Int): Int? {
        require(Manifest.permission.READ_PHONE_STATE)
        val active = subscriptions.activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }
        val wanted = when {
            subscriptionId != 0 -> subscriptionId
            active.size == 1 -> active.single()
            else -> SubscriptionManager.getDefaultVoiceSubscriptionId()
        }
        return wanted.takeIf { it in active }
    }

    override fun isEmergency(digits: String): Boolean = try {
        dev.simbridge.link.call.systemEmergency(telephony, digits) ?: false
    } catch (_: RuntimeException) {
        false // a code is not a call; the ones that are emergency numbers everywhere are refused anyway
    }

    @SuppressLint("MissingPermission")
    override fun run(subscriptionId: Int, code: String, done: (UssdPort.Outcome) -> Unit) {
        require(Manifest.permission.CALL_PHONE)
        val callback = object : TelephonyManager.UssdResponseCallback() {
            override fun onReceiveUssdResponse(manager: TelephonyManager, request: String, response: CharSequence?) =
                onDesk { done(UssdPort.Outcome.Answer(response?.toString().orEmpty())) }

            override fun onReceiveUssdResponseFailed(manager: TelephonyManager, request: String, failureCode: Int) =
                onDesk { done(if (failureCode == TelephonyManager.USSD_ERROR_SERVICE_UNAVAIL) UssdPort.Outcome.NoService else UssdPort.Outcome.Refused) }
        }
        telephony.createForSubscriptionId(subscriptionId).sendUssdRequest(code, callback, Handler(Looper.getMainLooper()))
    }
}
