package dev.simbridge.link.call

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.PhoneAccount
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.protocol.v1.CallState
import java.util.IdentityHashMap

/**
 * The second, better source of calls: Android binds it during calls, next to the dialer's own screen, once the user
 * has allowed MANAGE_ONGOING_CALLS. Has no screen and never becomes the dialer. Also starts our process for a call.
 */
class CallService : InCallService() {
    private val calls = IdentityHashMap<Call, Handle>()

    private inner class Handle(private val call: Call) : Call.Callback(), ServiceCall {
        override fun answer() = call.answer(call.details.videoState)
        override fun reject() = if (Build.VERSION.SDK_INT >= 30) call.reject(Call.REJECT_REASON_DECLINED) else call.reject(false, null)
        override fun end() = call.disconnect()
        override fun hold() = call.hold()
        override fun unhold() = call.unhold()
        override fun startTone(digit: Char) = call.playDtmfTone(digit)
        override fun stopTone() = call.stopDtmfTone()
        override fun setMuted(muted: Boolean) = this@CallService.setMuted(muted)

        // The replacements need API 34 and endpoints that arrive later.
        @Suppress("DEPRECATION")
        override fun toEar() {
            if (callAudioState?.route == CallAudioState.ROUTE_SPEAKER) setAudioRoute(CallAudioState.ROUTE_WIRED_OR_EARPIECE)
        }

        override fun onStateChanged(call: Call, state: Int) = tell()
        override fun onDetailsChanged(call: Call, details: Call.Details) = tell()

        fun tell() {
            @Suppress("DEPRECATION")
            val info = info(call.details, if (Build.VERSION.SDK_INT >= 31) call.details.state else call.state)
            SimBridgeLink.withCalls(this@CallService) { it.onServiceCall(this, info) }
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        SimBridgeLink.onCall(this)
        return super.onBind(intent)
    }

    override fun onCallAdded(call: Call) {
        // Calls of other apps (VoIP) and calls on another device are not ours to show.
        if (call.details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) || call.details.hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL)) return
        val handle = Handle(call)
        calls[call] = handle
        call.registerCallback(handle)
        handle.tell()
    }

    override fun onCallRemoved(call: Call) {
        val handle = calls.remove(call) ?: return
        call.unregisterCallback(handle)
        SimBridgeLink.withCalls(this) { it.onServiceCallRemoved(handle) }
    }

    @Deprecated("The replacement needs API 34.")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        if (audioState.route == CallAudioState.ROUTE_SPEAKER) SimBridgeLink.withCalls(this) { it.onSpeaker() }
    }

    override fun onUnbind(intent: Intent): Boolean {
        calls.forEach { (call, handle) -> call.unregisterCallback(handle) }
        calls.clear()
        SimBridgeLink.withCalls(this) { it.onServiceGone() }
        return super.onUnbind(intent)
    }

    private fun info(details: Call.Details, now: Int): CallInfo {
        val state = callState(now)
        return CallInfo(
            state = state,
            incoming = direction(details) == Call.Details.DIRECTION_INCOMING ||
                (direction(details) == Call.Details.DIRECTION_UNKNOWN && state == CallState.State.RINGING),
            address = number(details.handle, details.handlePresentation),
            subscriptionId = subscription(details),
            connectedAtMs = maxOf(0L, details.connectTimeMillis),
            endReason = endReason(details.disconnectCause?.code ?: DisconnectCause.UNKNOWN),
            emergency = details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) ||
                details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE),
            canHold = details.can(Call.Details.CAPABILITY_HOLD),
        )
    }

    /** Android 10 (API 29) tells it; this service is only bound from 12 on, but nothing here must fail before. */
    private fun direction(details: Call.Details): Int = if (Build.VERSION.SDK_INT >= 29) details.callDirection else Call.Details.DIRECTION_UNKNOWN

    private fun number(handle: Uri?, presentation: Int): String =
        if (presentation == TelecomManager.PRESENTATION_ALLOWED && handle?.scheme == PhoneAccount.SCHEME_TEL) handle.schemeSpecificPart.orEmpty() else ""

    private fun subscription(details: Call.Details): Int {
        val account = details.accountHandle ?: return 0
        val id = try {
            Sims.subscription(this, account)
        } catch (_: SecurityException) {
            return 0 // no READ_PHONE_STATE
        }
        return if (dev.simbridge.link.OldAndroid.validSubscription(id)) id else 0
    }

    internal companion object {
        /** Null: no change for the iPhone. */
        fun callState(state: Int): CallState.State? = when (state) {
            Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> CallState.State.RINGING
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_PULLING_CALL -> CallState.State.DIALING
            Call.STATE_ACTIVE -> CallState.State.ACTIVE
            Call.STATE_HOLDING -> CallState.State.HOLDING
            Call.STATE_DISCONNECTED -> CallState.State.ENDED
            else -> null // NEW, DISCONNECTING, AUDIO_PROCESSING
        }

        fun endReason(cause: Int): CallState.EndReason = when (cause) {
            DisconnectCause.LOCAL, DisconnectCause.CANCELED -> CallState.EndReason.LOCAL
            DisconnectCause.REMOTE -> CallState.EndReason.REMOTE
            DisconnectCause.REJECTED -> CallState.EndReason.REJECTED
            DisconnectCause.MISSED -> CallState.EndReason.MISSED
            DisconnectCause.ANSWERED_ELSEWHERE -> CallState.EndReason.ANSWERED_ELSEWHERE
            DisconnectCause.BUSY, DisconnectCause.ERROR, DisconnectCause.RESTRICTED,
            DisconnectCause.CONNECTION_MANAGER_NOT_SUPPORTED,
            -> CallState.EndReason.FAILED
            else -> CallState.EndReason.END_REASON_UNSPECIFIED
        }
    }
}
