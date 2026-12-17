package ca.cgagnier.wlednativeandroid.service.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeout
import java.util.UUID

/**
 * Android GATT central for the ble_json service. Scans on the service UUID already in the
 * advertisement, requests MTU 517, and caps writes at ATT MTU − 3 (max 512).
 */
@SuppressLint("MissingPermission")
class AndroidBleCentral(private val context: Context) : BleCentral {
    private val sightingsFlow = MutableSharedFlow<BleSighting>(
        extraBufferCapacity = SIGHTING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val sightings: Flow<BleSighting> = sightingsFlow.asSharedFlow()
    private val lastEmitMs = mutableMapOf<String, Long>()
    private var scanCallback: ScanCallback? = null

    private val adapter
        get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    override fun startScan() {
        if (!context.canScanBle()) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        stopScan()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                emitSighting(result)
            }
        }
        scanCallback = callback
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid.fromString(BleJsonProtocol.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
    }

    override fun stopScan() {
        val callback = scanCallback ?: return
        scanCallback = null
        if (!context.canScanBle()) return
        adapter?.bluetoothLeScanner?.stopScan(callback)
    }

    override suspend fun open(platformId: String): BlePeripheral {
        if (!context.canConnectBle()) throw BleUnavailableException("Bluetooth connect permission is missing")
        val device = adapter?.getRemoteDevice(platformId)
            ?: throw BleUnavailableException("Bluetooth is off")
        val session = AndroidGattSession(context, device)
        session.connect()
        return session
    }

    override suspend fun readInfo(platformId: String): ByteArray {
        val peripheral = open(platformId)
        return try {
            (peripheral as AndroidGattSession).readInfoCharacteristic()
        } finally {
            peripheral.close()
        }
    }

    private fun emitSighting(result: ScanResult) {
        val address = result.device?.address ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = lastEmitMs[address] ?: 0L
        if (now - previous < SIGHTING_INTERVAL_MS) return
        lastEmitMs[address] = now
        val name = result.scanRecord?.deviceName
        sightingsFlow.tryEmit(BleSighting(address, name, result.rssi))
    }

    private companion object {
        const val SIGHTING_BUFFER = 32
        const val SIGHTING_INTERVAL_MS = 2_000L
    }
}

internal fun Context.canScanBle(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    hasPermission(android.Manifest.permission.BLUETOOTH_SCAN)
} else {
    hasPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
}

internal fun Context.canConnectBle(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    hasPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
} else {
    true
}

private fun Context.hasPermission(name: String): Boolean =
    checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
private class AndroidGattSession(private val context: Context, private val device: BluetoothDevice) : BlePeripheral {
    private val notificationsFlow = MutableSharedFlow<ByteArray>(
        extraBufferCapacity = NOTIFY_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val notifications: Flow<ByteArray> = notificationsFlow.asSharedFlow()

    private val ready = CompletableDeferred<Unit>()
    private var gatt: BluetoothGatt? = null
    private var mtu = BleJsonProtocol.DEFAULT_ATT_MTU
    private var rx: BluetoothGattCharacteristic? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var info: BluetoothGattCharacteristic? = null
    private var writeWaiter: CompletableDeferred<Boolean>? = null
    private var infoWaiter: CompletableDeferred<ByteArray>? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (!gatt.requestMtu(BleJsonProtocol.REQUESTED_MTU)) gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                failWaiters(BleUnavailableException("Bluetooth disconnected ($status)"))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this@AndroidGattSession.mtu = mtu
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.completeExceptionally(BleUnavailableException("service discovery failed ($status)"))
                return
            }
            val service = gatt.getService(uuid(BleJsonProtocol.SERVICE_UUID))
            rx = service?.getCharacteristic(uuid(BleJsonProtocol.RX_UUID))
            tx = service?.getCharacteristic(uuid(BleJsonProtocol.TX_UUID))
            info = service?.getCharacteristic(uuid(BleJsonProtocol.INFO_UUID))
            val notify = tx
            if (rx == null || notify == null) {
                ready.completeExceptionally(BleUnavailableException("ble_json characteristics missing"))
                return
            }
            gatt.setCharacteristicNotification(notify, true)
            writeCccd(gatt, notify)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!ready.isCompleted) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    ready.complete(Unit)
                } else {
                    ready.completeExceptionally(BleUnavailableException("notify subscribe failed ($status)"))
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            writeWaiter?.complete(status == BluetoothGatt.GATT_SUCCESS)
            writeWaiter = null
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            notificationsFlow.tryEmit(value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            notificationsFlow.tryEmit(value)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                infoWaiter?.complete(value)
            } else {
                infoWaiter?.completeExceptionally(BleUnavailableException("INFO read failed ($status)"))
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            @Suppress("DEPRECATION")
            val value = characteristic.value
            if (status == BluetoothGatt.GATT_SUCCESS && value != null) {
                infoWaiter?.complete(value)
            } else {
                infoWaiter?.completeExceptionally(BleUnavailableException("INFO read failed ($status)"))
            }
        }
    }

    suspend fun connect() {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            withTimeout(CONNECT_TIMEOUT_MS) { ready.await() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            close()
            throw BleTimeoutException("Bluetooth connect timed out", e)
        }
    }

    suspend fun readInfoCharacteristic(): ByteArray {
        val characteristic = info ?: throw BleUnavailableException("INFO characteristic missing")
        val waiter = CompletableDeferred<ByteArray>()
        infoWaiter = waiter
        val gatt = gatt ?: throw BleUnavailableException("Bluetooth is not connected")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.readCharacteristic(characteristic)
        } else {
            @Suppress("DEPRECATION")
            gatt.readCharacteristic(characteristic)
        }
        return withTimeout(CONNECT_TIMEOUT_MS) { waiter.await() }
    }

    override fun chunkSize(): Int {
        val payload = (mtu - BleJsonProtocol.ATT_OVERHEAD).coerceAtLeast(MIN_CHUNK)
        return payload.coerceAtMost(BleJsonProtocol.MAX_WRITE_CHUNK)
    }

    override suspend fun write(value: ByteArray, withResponse: Boolean) {
        val characteristic = rx ?: throw BleUnavailableException("RX characteristic missing")
        val gatt = gatt ?: throw BleUnavailableException("Bluetooth is not connected")
        val waiter = CompletableDeferred<Boolean>()
        writeWaiter = waiter
        val writeType = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
        if (!started) throw BleUnavailableException("Bluetooth write was rejected")
        val ok = try {
            withTimeout(WRITE_TIMEOUT_MS) { waiter.await() }
        } catch (e: TimeoutCancellationException) {
            writeWaiter = null
            throw BleUnavailableException("Bluetooth write timed out", e)
        }
        if (!ok) throw BleUnavailableException("Bluetooth write failed")
    }

    private fun failWaiters(error: BleUnavailableException) {
        if (!ready.isCompleted) ready.completeExceptionally(error)
        val write = writeWaiter
        writeWaiter = null
        if (write != null && !write.isCompleted) write.completeExceptionally(error)
        val info = infoWaiter
        infoWaiter = null
        if (info != null && !info.isCompleted) info.completeExceptionally(error)
    }

    override suspend fun close() {
        gatt?.close()
        gatt = null
    }

    private fun writeCccd(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val descriptor = characteristic.getDescriptor(uuid(CCCD_UUID)) ?: run {
            if (!ready.isCompleted) ready.complete(Unit)
            return
        }
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun uuid(value: String): UUID = UUID.fromString(value)

    private companion object {
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        const val NOTIFY_BUFFER = 256
        const val MIN_CHUNK = 20
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
