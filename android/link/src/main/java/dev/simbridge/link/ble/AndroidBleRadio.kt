package dev.simbridge.link.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import dev.simbridge.link.LinkBytes
import dev.simbridge.protocol.link.LinkServer

/** Android's GATT server, advertiser and L2CAP server. Only translates; see [BlePeripheral]. */
@SuppressLint("MissingPermission") // BlePeripheral asks power() first and tolerates SecurityException
internal class AndroidBleRadio(private val context: Context, private val server: LinkServer) : BleRadio<BluetoothDevice> {
    private val manager: BluetoothManager? = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter

    // Read by notify() on any thread.
    @Volatile
    private var gatt: BluetoothGattServer? = null

    @Volatile
    private var tx: BluetoothGattCharacteristic? = null
    private var l2cap: L2capServer? = null
    private var advertising: AdvertisingSetCallback? = null

    override fun power(): BleRadio.Power = when {
        adapter == null -> BleRadio.Power.UNAVAILABLE
        !hasPermissions() -> BleRadio.Power.NO_PERMISSION
        !adapter.isEnabled -> BleRadio.Power.OFF
        else -> BleRadio.Power.ON
    }

    /** Before Android 12 they come with the install. */
    private fun hasPermissions() = Build.VERSION.SDK_INT < 31 ||
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
            .all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun openServer(events: BleServerEvents<BluetoothDevice>): Boolean {
        l2cap = L2capServer.open(checkNotNull(adapter), server)
        val service = BluetoothGattService(BleUuids.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(BleUuids.INFO, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ),
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(BleUuids.RX, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE),
        )
        val tx = BluetoothGattCharacteristic(BleUuids.TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        tx.addDescriptor(
            BluetoothGattDescriptor(BleUuids.CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE),
        )
        service.addCharacteristic(tx)
        this.tx = tx
        gatt = manager?.openGattServer(context, Callback(events))
        return gatt?.addService(service) == true
    }

    override fun closeServer() {
        l2cap?.close()
        l2cap = null
        val old = gatt
        gatt = null
        tx = null
        old?.close()
    }

    override fun psm(): Int = l2cap?.psm ?: 0

    /** As startAdvertising(BALANCED, MEDIUM) does it, but Android also tells when it stops. */
    override fun advertise(onEvent: (BleRadio.Advertising) -> Unit): Boolean {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return false
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        // Nothing but the service UUID: no name, no id, no transmit power.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleUuids.SERVICE))
            .build()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(advertisingSet: AdvertisingSet?, txPower: Int, status: Int) =
                onEvent(if (status == ADVERTISE_SUCCESS) BleRadio.Advertising.STARTED else BleRadio.Advertising.FAILED)

            override fun onAdvertisingEnabled(advertisingSet: AdvertisingSet?, enable: Boolean, status: Int) = onEvent(
                when {
                    status != ADVERTISE_SUCCESS -> BleRadio.Advertising.FAILED
                    enable -> BleRadio.Advertising.STARTED
                    else -> BleRadio.Advertising.STOPPED
                },
            )

            override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) = onEvent(BleRadio.Advertising.STOPPED)
        }
        advertising = callback
        advertiser.startAdvertisingSet(parameters, data, null, null, null, callback)
        return true
    }

    override fun stopAdvertising() {
        val callback = advertising ?: return
        advertising = null
        adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(callback)
    }

    override fun notify(central: BluetoothDevice, fragment: ByteArray): Boolean {
        val server = gatt ?: return false
        val characteristic = tx ?: return false
        return try {
            val sent = if (Build.VERSION.SDK_INT >= 33) {
                server.notifyCharacteristicChanged(central, characteristic, false, fragment) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                synchronized(characteristic) { // the value is shared by all devices until the call has copied it
                    characteristic.value = fragment
                    server.notifyCharacteristicChanged(central, characteristic, false)
                }
            }
            if (sent) LinkBytes.bluetooth.onSent(fragment.size)
            sent
        } catch (_: RuntimeException) {
            false // no permission any more, or Bluetooth is going off
        }
    }

    override fun respond(central: BluetoothDevice, requestId: Int, status: Int, offset: Int, value: ByteArray?) {
        gatt?.sendResponse(central, requestId, status, offset, value)
    }

    override fun disconnect(central: BluetoothDevice) {
        gatt?.cancelConnection(central)
    }

    /** Not a new connection: the link is up. No autoConnect, so nothing is tried again later. */
    override fun hold(central: BluetoothDevice) {
        gatt?.connect(central, false)
    }

    /**
     * AOSP ends a link when the last app that holds it lets go, and an incoming one is held by nobody: then [disconnect]
     * changes nothing. Seen in the source, not on a phone.
     */
    override fun drop(central: BluetoothDevice) {
        val server = gatt ?: return
        server.connect(central, false)
        server.cancelConnection(central)
    }

    override fun connected(): Collection<BluetoothDevice> = manager?.getConnectedDevices(BluetoothProfile.GATT_SERVER).orEmpty()

    override fun address(central: BluetoothDevice): String = central.address

    override fun settle() = try {
        Thread.sleep(SETTLE_MS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }

    private class Callback(private val events: BleServerEvents<BluetoothDevice>) : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) = events.onReady(status == BluetoothGatt.GATT_SUCCESS)

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> events.onConnected(device)
                BluetoothProfile.STATE_DISCONNECTED -> events.onDisconnected(device)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = events.onMtu(device, mtu)

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) =
            events.onRead(device, requestId, offset, characteristic.uuid)

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            LinkBytes.bluetooth.onReceived(value?.size ?: 0)
            events.onWrite(device, requestId, characteristic.uuid, preparedWrite, responseNeeded, offset, value)
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) = events.onExecuteWrite(device, requestId)

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) =
            events.onDescriptorRead(device, requestId, offset)

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) = events.onDescriptorWrite(device, requestId, descriptor.uuid, preparedWrite, responseNeeded, offset, value)

        override fun onNotificationSent(device: BluetoothDevice, status: Int) =
            events.onNotificationSent(device, status == BluetoothGatt.GATT_SUCCESS)
    }

    private companion object {
        const val SETTLE_MS = 200L
    }
}
