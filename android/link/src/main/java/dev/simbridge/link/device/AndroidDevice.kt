package dev.simbridge.link.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Sim
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.SimSignal

private fun Context.granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private fun Context.activeSims(): List<SubscriptionInfo> = try {
    if (!granted(Manifest.permission.READ_PHONE_STATE)) emptyList()
    else getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty()
} catch (_: SecurityException) {
    emptyList()
}

internal class AndroidSimSource(private val context: Context) : SimSource {
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)

    override fun current(): SimList = SimList.newBuilder()
        .addAllSims(
            context.activeSims().sortedBy { it.simSlotIndex }.map { info ->
                Sim.newBuilder()
                    .setSubscriptionId(info.subscriptionId)
                    .setSlotIndex(maxOf(0, info.simSlotIndex))
                    .setDisplayName(info.displayName?.toString().orEmpty())
                    .setCarrierName(info.carrierName?.toString().orEmpty())
                    .setNumber(number(info))
                    .setColorArgb(info.iconTint)
                    .build()
            },
        )
        .setDefaultSmsSubscriptionId(maxOf(0, SubscriptionManager.getDefaultSmsSubscriptionId()))
        .setDefaultVoiceSubscriptionId(maxOf(0, SubscriptionManager.getDefaultVoiceSubscriptionId()))
        .build()

    private fun number(info: SubscriptionInfo): String {
        if (!context.granted(Manifest.permission.READ_PHONE_NUMBERS)) return ""
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                subscriptions.getPhoneNumber(info.subscriptionId)
            } else {
                @Suppress("DEPRECATION")
                info.number.orEmpty()
            }
        } catch (_: SecurityException) {
            ""
        }
    }
}

internal class AndroidDeviceStatusSource(private val context: Context, private val audio: CallAudioState) : DeviceStatusSource {
    override fun current(): DeviceStatus {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val state = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val reason = audio.unavailableReason()
        return DeviceStatus.newBuilder()
            .setBatteryPercent(if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else 0)
            .setCharging(state == BatteryManager.BATTERY_STATUS_CHARGING || state == BatteryManager.BATTERY_STATUS_FULL)
            .setCallAudioReady(reason == null)
            .setCallAudioUnavailableReason(reason.orEmpty())
            .addAllSignals(context.activeSims().mapNotNull(::signal))
            .build()
    }

    /** Null on Android 8, which has no public signal level of one SIM: none is told rather than a wrong one. */
    private fun signal(info: SubscriptionInfo): SimSignal? {
        if (Build.VERSION.SDK_INT < 28) return null
        val telephony = context.getSystemService(TelephonyManager::class.java).createForSubscriptionId(info.subscriptionId)
        val type = try {
            if (context.granted(Manifest.permission.READ_PHONE_STATE)) telephony.dataNetworkType else TelephonyManager.NETWORK_TYPE_UNKNOWN
        } catch (_: SecurityException) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        }
        return SimSignal.newBuilder()
            .setSubscriptionId(info.subscriptionId)
            .setLevel((telephony.signalStrength?.level ?: 0).coerceIn(0, 4))
            .setNetworkType(networkName(type))
            .build()
    }

    private fun networkName(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        -> "HSPA"
        TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "UMTS"
        TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
        TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
        else -> ""
    }
}
