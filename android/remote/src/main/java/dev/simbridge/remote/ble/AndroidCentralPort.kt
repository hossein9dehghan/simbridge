package dev.simbridge.remote.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import dev.simbridge.link.LinkBytes
import dev.simbridge.link.ble.BleUuids
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Android's Bluetooth LE as a central. Only translates; see [QueuedCentral]. */
@SuppressLint("MissingPermission") // power() is asked first, and SecurityException is expected
class AndroidCentralPort(private val context: Context, private val onScanReceiver: Class<out BroadcastReceiver>) : CentralPort {
    private val manager: BluetoothManager? = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
    private lateinit var events: CentralPort.Events
    private val gatts = ConcurrentHashMap<Long, BluetoothGatt>()
    private val handles = AtomicLong()

    /** As the scan gave them: with the kind of their address, which a text does not have. */
    private val seen = object : LinkedHashMap<String, BluetoothDevice>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BluetoothDevice>) = size > 32
    }
    private var fastScan: ScanCallback? = null
    private var slowScan = false

    override fun power(): BlePower = when {
        adapter == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) -> BlePower.UNAVAILABLE
        !hasPermissions(context) -> BlePower.NO_PERMISSION
        !adapter.isEnabled -> BlePower.OFF
        // Without it Android 10 and 11 find nothing, and say nothing.
        Build.VERSION.SDK_INT < 31 && !dev.simbridge.link.OldAndroid.locationOn(context) -> BlePower.NO_LOCATION
        else -> BlePower.ON
    }

    override fun begin(events: CentralPort.Events) {
        this.events = events
        val changes = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT < 31) changes.addAction(LocationManager.MODE_CHANGED_ACTION)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (adapter?.state == BluetoothAdapter.STATE_TURNING_OFF) events.onPower(BlePower.OFF) else events.onPower(power())
            }
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, changes, Context.RECEIVER_NOT_EXPORTED)
        else @SuppressLint("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, changes) // both come from the system only
    }

    // ------------------------------------------------------------ scanning

    private val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUuids.SERVICE)).build())
    private val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    /**
     * While somebody may wait: with all the power, to a callback. Otherwise by the Bluetooth chip with little power, to a broadcast, which also wakes
     * this phone and starts this process if Android ended it.
     */
    override fun startScan(fast: Boolean): Boolean {
        val scanner = scanner ?: return false
        if (fast) {
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) = found(result)
                override fun onBatchScanResults(results: List<ScanResult>) = results.forEach(::found)
                override fun onScanFailed(errorCode: Int) {
                    if (fastScan === this) events.onScanFailed()
                }
            }
            fastScan = callback
            scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            return true
        }
        slowScan = scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), pending()) == 0
        return slowScan
    }

    override fun stopScan() {
        val callback = fastScan
        fastScan = null
        if (callback != null) scanner?.stopScan(callback)
        // Also one of an earlier process.
        slowScan = false
        scanner?.stopScan(pending())
    }

    /** Android puts the results in, so it has to be mutable; it is explicit, and the receiver is not exported. */
    private fun pending(): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, onScanReceiver), PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
    )

    /** Also from the broadcast. */
    fun found(result: ScanResult) {
        val device = result.device ?: return
        synchronized(seen) { seen[device.address] = device }
        events.onFound(device.address)
    }

    // ------------------------------------------------------------ connections

    private fun device(address: String): BluetoothDevice? = synchronized(seen) { seen[address] } ?: when {
        !BluetoothAdapter.checkBluetoothAddress(address) -> null
        // What advertises has a random address.
        Build.VERSION.SDK_INT >= 33 -> adapter?.getRemoteLeDevice(address, BluetoothDevice.ADDRESS_TYPE_RANDOM)
        else -> adapter?.getRemoteDevice(address)
    }

    override fun open(address: String, direct: Boolean): Long? {
        val device = device(address) ?: return null
        val handle = handles.incrementAndGet()
        val gatt = device.connectGatt(context, !direct, Callback(handle), BluetoothDevice.TRANSPORT_LE) ?: return null
        gatts[handle] = gatt
        return handle
    }

    override fun disconnect(handle: Long) {
        gatts[handle]?.disconnect()
    }

    override fun close(handle: Long) {
        gatts.remove(handle)?.close()
    }

    override fun requestMtu(handle: Long, mtu: Int) = gatts[handle]?.requestMtu(mtu) ?: false
    override fun discover(handle: Long) = gatts[handle]?.discoverServices() ?: false
    override fun readSignal(handle: Long) = gatts[handle]?.readRemoteRssi() ?: false

    private fun characteristic(gatt: BluetoothGatt, uuid: java.util.UUID): BluetoothGattCharacteristic? = gatt.getService(BleUuids.SERVICE)?.getCharacteristic(uuid)

    override fun readInfo(handle: Long): Boolean {
        val gatt = gatts[handle] ?: return false
        return gatt.readCharacteristic(characteristic(gatt, BleUuids.INFO) ?: return false)
    }

    override fun subscribe(handle: Long): Boolean {
        val gatt = gatts[handle] ?: return false
        val tx = characteristic(gatt, BleUuids.TX) ?: return false
        val cccd = tx.getDescriptor(BleUuids.CCCD) ?: return false
        if (!gatt.setCharacteristicNotification(tx, true)) return false
        if (Build.VERSION.SDK_INT >= 33) return gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        @Suppress("DEPRECATION")
        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        return gatt.writeDescriptor(cccd)
    }

    override fun write(handle: Long, value: ByteArray): Boolean {
        val gatt = gatts[handle] ?: return false
        val rx = characteristic(gatt, BleUuids.RX) ?: return false
        val began = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(rx, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            rx.value = value
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(rx)
        }
        if (began) LinkBytes.bluetooth.onSent(value.size)
        return began
    }

    override fun hurry(handle: Long, on: Boolean) {
        val gatt = gatts[handle] ?: return
        gatt.requestConnectionPriority(if (on) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        // When the first steps are over, so that it disturbs none of them.
        if (!on && adapter?.isLe2MPhySupported == true) gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
    }

    /** Hidden in Android, and the only thing that helps when it remembers services that are not there any more. Without it the next connection may fail too. */
    @SuppressLint("DiscouragedPrivateApi")
    override fun forgetServices(handle: Long) {
        val gatt = gatts[handle] ?: return
        try {
            BluetoothGatt::class.java.getMethod("refresh").invoke(gatt)
        } catch (_: ReflectiveOperationException) {
        }
    }

    override fun openL2cap(address: String, psm: Int): ByteStream? {
        var socket: BluetoothSocket? = null
        return try {
            if (Build.VERSION.SDK_INT < 29) return null // Android 8 and 9 have no L2CAP channels: call sound only over Wi-Fi
            socket = device(address)?.createInsecureL2capChannel(psm) ?: return null
            socket.connect()
            Stream(socket)
        } catch (_: IOException) {
            try {
                socket?.close()
            } catch (_: IOException) {
            }
            null
        }
    }

    private class Stream(private val socket: BluetoothSocket) : ByteStream {
        override val input = LinkBytes.bluetooth.count(socket.inputStream)
        override val output = LinkBytes.bluetooth.count(socket.outputStream)
        override val maxWrite = socket.maxTransmitPacketSize
        override fun close() = socket.close()
    }

    private inner class Callback(private val handle: Long) : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) events.onConnected(handle)
            else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) events.onDisconnected(handle, reason(status))
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = events.onMtu(handle, mtu, status == BluetoothGatt.GATT_SUCCESS)

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            fun has(uuid: java.util.UUID, property: Int) = characteristic(gatt, uuid)?.let { it.properties and property != 0 } == true
            val ok = status == BluetoothGatt.GATT_SUCCESS && has(BleUuids.INFO, BluetoothGattCharacteristic.PROPERTY_READ) && has(BleUuids.RX, BluetoothGattCharacteristic.PROPERTY_WRITE) &&
                has(BleUuids.TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY)
            events.onDiscovered(handle, ok)
        }

        @Deprecated("Before Android 13")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            events.onRead(handle, characteristic.value?.copyOf(), status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            events.onRead(handle, value.copyOf(), status == BluetoothGatt.GATT_SUCCESS)

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = events.onWritten(handle, status == BluetoothGatt.GATT_SUCCESS)

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = events.onSubscribed(handle, status == BluetoothGatt.GATT_SUCCESS)

        @Deprecated("Before Android 13")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            characteristic.value?.let { notified(characteristic, it.copyOf()) }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) = notified(characteristic, value.copyOf())

        private fun notified(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid != BleUuids.TX) return
            LinkBytes.bluetooth.onReceived(value.size)
            events.onNotified(handle, value)
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) = events.onSignal(handle, rssi, status == BluetoothGatt.GATT_SUCCESS)

        /** Android 12 and later. */
        override fun onServiceChanged(gatt: BluetoothGatt) = events.onServicesChanged(handle)
    }

    companion object {
        /** HCI's numbers. */
        private fun reason(status: Int): DisconnectReason = when (status) {
            0x08 -> DisconnectReason.TIMEOUT
            0x13, 0x14, 0x15 -> DisconnectReason.REMOTE
            0x16 -> DisconnectReason.LOCAL
            else -> DisconnectReason.OTHER
        }

        /** To be asked for. Android 10 and 11 ask for the location, which SimBridge does not use. */
        val permissions: List<String>
            get() = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

        fun hasPermissions(context: Context): Boolean = permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
}
