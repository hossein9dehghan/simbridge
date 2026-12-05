package dev.simbridge.link.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/** Android's own answer; before Android 10 the older call, which knows the numbers of the SIMs too. */
@Suppress("DEPRECATION")
internal fun systemEmergency(telephony: TelephonyManager?, number: String): Boolean? = when {
    Build.VERSION.SDK_INT >= 29 -> telephony?.isEmergencyNumber(number)
    else -> PhoneNumberUtils.isEmergencyNumber(number)
}

internal fun lineState(state: Int): LineState = when (state) {
    TelephonyManager.CALL_STATE_RINGING -> LineState.RINGING
    TelephonyManager.CALL_STATE_OFFHOOK -> LineState.OFFHOOK
    else -> LineState.IDLE
}

/** TelecomManager and TelephonyManager. Works in the background and with the phone locked; the app is not the dialer. */
internal class AndroidCallControl(private val context: Context) : CallControl {
    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)

    private fun require(permission: String) {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) throw SecurityException(permission)
    }

    @SuppressLint("MissingPermission") // checked
    private fun activeSubscriptions(): List<Int> {
        require(Manifest.permission.READ_PHONE_STATE)
        return subscriptions.activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }
    }

    @SuppressLint("MissingPermission")
    override fun lines(): Map<Int, LineState> =
        activeSubscriptions().associateWith { lineState(Sims.callState(telephony, it)) }

    // Deprecated in favour of InCallService, which the user has to allow first (see CallService).
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun answer() {
        require(Manifest.permission.ANSWER_PHONE_CALLS)
        telecom.acceptRingingCall()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun end(): Boolean {
        require(Manifest.permission.ANSWER_PHONE_CALLS)
        if (Build.VERSION.SDK_INT >= 28) return telecom.endCall()
        require(Manifest.permission.CALL_PHONE)
        return OldEndCall.end(telephony)
    }

    override fun resolveSubscription(subscriptionId: Int): Int? {
        val active = activeSubscriptions()
        val wanted = when {
            subscriptionId != 0 -> subscriptionId
            active.size == 1 -> active.single() // also when Android is set to ask
            else -> SubscriptionManager.getDefaultVoiceSubscriptionId()
        }
        return wanted.takeIf { it in active && account(it) != null }
    }

    @SuppressLint("MissingPermission")
    private fun account(subscriptionId: Int): PhoneAccountHandle? {
        require(Manifest.permission.READ_PHONE_STATE)
        return telecom.callCapablePhoneAccounts.firstOrNull { Sims.subscription(context, it) == subscriptionId }
    }

    override fun isEmergency(address: String): Boolean = PhoneNumbers.isEmergency(address) { systemEmergency(telephony, it) }

    /** Always with the SIM, so that Android never asks on its screen. Emergency numbers would only open the dialer. */
    @SuppressLint("MissingPermission")
    override fun place(subscriptionId: Int, address: String) {
        require(Manifest.permission.CALL_PHONE)
        val account = account(subscriptionId) ?: throw IllegalStateException("no phone account")
        val extras = Bundle().apply { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account) }
        telecom.placeCall(Uri.fromParts(PhoneAccount.SCHEME_TEL, address, null), extras)
    }
}

/**
 * Android 8.0 and 8.1 have no public way for an app that is not the dialer to end or refuse a call (`TelecomManager.endCall` is from 9).
 * The phone's own `ITelephony.endCall`, which needs CALL_PHONE, is what that call later wraps; before 9 there is no list of hidden APIs.
 * False if this phone does not have it: the call then goes on, and the iPhone shows it as it is.
 */
@SuppressLint("DiscouragedPrivateApi", "SoonBlockedPrivateApi") // used only before Android 9, which has no list of hidden APIs
internal object OldEndCall {
    fun end(telephony: TelephonyManager): Boolean = try {
        val getter = TelephonyManager::class.java.getDeclaredMethod("getITelephony").apply { isAccessible = true }
        val service = getter.invoke(telephony) ?: return false
        service.javaClass.getMethod("endCall").invoke(service) as? Boolean ?: false
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: RuntimeException) {
        false
    }
}
