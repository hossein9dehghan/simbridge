package dev.simbridge.link.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import dev.simbridge.link.LinkState
import dev.simbridge.link.history.ConnectionHistory
import dev.simbridge.protocol.link.KeepAwake
import dev.simbridge.protocol.link.LinkServer
import java.util.concurrent.Executors

/** Connects [BlePeripheral], which has the rules, with Android. Follows Bluetooth being turned off and on. */
internal class BleTransport(
    private val context: Context,
    server: LinkServer,
    awake: KeepAwake,
    history: ConnectionHistory,
    onState: (LinkState.Bluetooth) -> Unit,
    recent: RecentCentrals,
) : AutoCloseable {
    private val peripheral = BlePeripheral(
        AndroidBleRadio(context, server), server,
        Executors.newSingleThreadScheduledExecutor { Thread(it, "simbridge-ble").apply { isDaemon = true } },
        awake, SystemClock::elapsedRealtime, history, onState, recent,
    )

    private val news = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> peripheral.onAdapter(true)
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> peripheral.onAdapter(false)
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> device(intent)?.let(peripheral::onLinkUp)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> device(intent)?.let(peripheral::onLinkDown)
            }
        }
    }

    private fun device(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    fun start() {
        // Sent by the Bluetooth process, which is not the system UID, hence EXPORTED. They are protected broadcasts.
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(news, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(news, filter)
        peripheral.start()
    }

    /** See [BlePeripheral.check]. */
    fun check() = peripheral.check()

    override fun close() {
        context.unregisterReceiver(news)
        peripheral.close()
    }
}
