package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized

/**
 * Swift installs the CoreBluetooth central here before Koin starts connections.
 * Methods are non-suspending so Swift can implement them without a continuation.
 */
interface BleCentralClient {
    fun setScanListener(listener: BleGattEvents?)
    fun startScan()
    fun stopScan()
    fun connect(platformId: String, listener: BleGattEvents)
    fun disconnect(platformId: String)
    fun requestMtu(platformId: String, mtu: Int)
    fun writeCharacteristic(platformId: String, value: ByteArray, withResponse: Boolean)
    fun readInfo(platformId: String)
}

interface BleGattEvents {
    fun onScan(platformId: String, name: String?, rssi: Int) {}
    fun onReady(platformId: String, chunkSize: Int) {}
    fun onNotification(platformId: String, value: ByteArray) {}
    fun onInfo(platformId: String, value: ByteArray) {}
    fun onWriteResult(platformId: String, success: Boolean) {}
    fun onDisconnected(platformId: String) {}
    fun onFailed(platformId: String, message: String) {}
}

object IosBleCentralRegistry {
    private val lock = SynchronizedObject()
    private var client: BleCentralClient? = null

    fun install(client: BleCentralClient) {
        synchronized(lock) { this.client = client }
    }

    fun clientOrNull(): BleCentralClient? = synchronized(lock) { client }
}
