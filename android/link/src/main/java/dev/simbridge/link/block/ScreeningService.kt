package dev.simbridge.link.block

import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.protocol.v1.BlockState.Screening

/**
 * Android asks about an incoming call before it rings, if the user gave SimBridge that role. Only calls that an iPhone's list is about are refused, and only if it
 * says so. Android's own block list is not touched: what is on it never comes here. With any doubt the call rings.
 */
class ScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        val refuse = try {
            Build.VERSION.SDK_INT >= 29 && details.callDirection == Call.Details.DIRECTION_INCOMING && SimBridgeLink.isEnabled(this) && refuses(details)
        } catch (_: RuntimeException) {
            false
        }
        respondToCall(
            details,
            if (!refuse) CallResponse.Builder().build()
            else CallResponse.Builder().setDisallowCall(true).setRejectCall(true).setSkipCallLog(false).setSkipNotification(true).build(),
        )
    }

    private fun refuses(details: Call.Details): Boolean {
        val number = details.handle?.schemeSpecificPart.orEmpty()
        val withheld = number.isEmpty() && details.handlePresentation == TelecomManager.PRESENTATION_RESTRICTED
        return BlockBook.rejects(SimBridgeLink.blocks(this).read(), number, withheld, { emergency(this, it) }, System.currentTimeMillis())
    }

    companion object {
        /** True also when it cannot be ruled out. */
        fun emergency(context: Context, number: String): Boolean =
            dev.simbridge.link.call.PhoneNumbers.isEmergency(number) { dev.simbridge.link.call.systemEmergency(context.getSystemService(TelephonyManager::class.java), it) }

        fun state(context: Context): Screening {
            // Before Android 10 only the dialer is asked about calls.
            if (Build.VERSION.SDK_INT < 29) return Screening.NOT_AVAILABLE
            val roles = context.getSystemService(RoleManager::class.java)
            return when {
                roles == null || !roles.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) -> Screening.NOT_AVAILABLE
                roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) -> Screening.ACTIVE
                else -> Screening.NOT_ALLOWED
            }
        }
    }
}
