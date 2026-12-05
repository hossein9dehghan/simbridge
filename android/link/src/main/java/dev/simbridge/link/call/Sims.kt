package dev.simbridge.link.call

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/**
 * What Android tells of a single SIM only since 11 and 12. Before that it has hidden methods that apps may still use (both on the "greylist" of 10 and 11); without
 * them the answer is the one that cannot be wrong with a single SIM, and is none with two.
 */
@SuppressLint("DiscouragedPrivateApi", "SoonBlockedPrivateApi")
internal object Sims {
    /** INVALID_SUBSCRIPTION_ID: unknown. Throws [SecurityException] without READ_PHONE_STATE. */
    @SuppressLint("MissingPermission") // told to the caller
    fun subscription(context: Context, account: PhoneAccountHandle): Int {
        val telephony = context.getSystemService(TelephonyManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) return telephony.getSubscriptionId(account)
        val known = context.getSystemService(TelecomManager::class.java).getPhoneAccount(account) ?: return SubscriptionManager.INVALID_SUBSCRIPTION_ID
        if (!known.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)) return SubscriptionManager.INVALID_SUBSCRIPTION_ID
        return try {
            TelephonyManager::class.java.getMethod("getSubIdForPhoneAccount", PhoneAccount::class.java).invoke(telephony, known) as Int
        } catch (_: ReflectiveOperationException) {
            onlySim(context)
        }
    }

    @SuppressLint("MissingPermission") // told to the caller
    private fun onlySim(context: Context): Int =
        context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().singleOrNull()?.subscriptionId ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID

    /** The state now. With two SIMs, where Android does not tell: the whole phone's, on both. */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission") // told to the caller
    fun callState(telephony: TelephonyManager, subscription: Int): Int {
        if (Build.VERSION.SDK_INT >= 31) return telephony.createForSubscriptionId(subscription).callStateForSubscription
        return try {
            TelephonyManager::class.java.getMethod("getCallState", Int::class.java).invoke(telephony, subscription) as Int
        } catch (_: ReflectiveOperationException) {
            telephony.callState
        }
    }
}
