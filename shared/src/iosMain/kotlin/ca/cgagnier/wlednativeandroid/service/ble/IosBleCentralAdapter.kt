package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeout

/**
 * Bridges [BleCentral] to the Swift CoreBluetooth client registered in [IosBleCentralRegistry].
 * [chunkSize] reported by Swift is already the maximum ATT write length.
 */
class IosBleCentralAdapter : BleCentral {
    private val sightingsFlow = MutableSharedFlow<BleSighting>(
        extraBufferCapacity = SIGHTING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val sightings: Flow<BleSighting> = sightingsFlow.asSharedFlow()

    private val scanListener = object : BleGattEvents {
        override fun onScan(platformId: String, name: String?, rssi: Int) {
            sightingsFlow.tryEmit(BleSighting(platformId, name, rssi))
        }
    }

    override fun startScan() {
        val client = clientOrThrow()
        client.setScanListener(scanListener)
        client.startScan()
    }

    override fun stopScan() {
        IosBleCentralRegistry.clientOrNull()?.stopScan()
    }

    override suspend fun open(platformId: String): BlePeripheral {
        val client = clientOrThrow()
        val peripheral = IosBlePeripheral(platformId, client)
        peripheral.connect()
        return peripheral
    }

    override suspend fun readInfo(platformId: String): ByteArray {
        val peripheral = open(platformId)
        return try {
            (peripheral as IosBlePeripheral).readInfoCharacteristic()
        } finally {
            peripheral.close()
        }
    }

    private fun clientOrThrow(): BleCentralClient = IosBleCentralRegistry.clientOrNull()
        ?: throw BleUnavailableException("Bluetooth central is not installed")

    private companion object {
        const val SIGHTING_BUFFER = 32
    }
}

private class IosBlePeripheral(private val platformId: String, private val client: BleCentralClient) : BlePeripheral {
    private val ready = CompletableDeferred<Int>()
    private val notificationsFlow = MutableSharedFlow<ByteArray>(
        extraBufferCapacity = NOTIFY_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val notifications: Flow<ByteArray> = notificationsFlow.asSharedFlow()
    private var chunk = DEFAULT_CHUNK
    private var writeWaiter: CompletableDeferred<Boolean>? = null
    private var infoWaiter: CompletableDeferred<ByteArray>? = null

    private val events = object : BleGattEvents {
        override fun onReady(platformId: String, chunkSize: Int) {
            chunk = chunkSize.coerceAtLeast(DEFAULT_CHUNK)
            if (!ready.isCompleted) ready.complete(chunk)
        }

        override fun onNotification(platformId: String, value: ByteArray) {
            notificationsFlow.tryEmit(value)
        }

        override fun onInfo(platformId: String, value: ByteArray) {
            infoWaiter?.complete(value)
        }

        override fun onWriteResult(platformId: String, success: Boolean) {
            writeWaiter?.complete(success)
        }

        override fun onDisconnected(platformId: String) {
            failWaiters(BleUnavailableException("Bluetooth disconnected"))
        }

        override fun onFailed(platformId: String, message: String) {
            failWaiters(BleUnavailableException(message))
        }
    }

    suspend fun connect() {
        client.connect(platformId, events)
        withTimeout(CONNECT_TIMEOUT_MS) { ready.await() }
        client.requestMtu(platformId, BleJsonProtocol.REQUESTED_MTU)
    }

    suspend fun readInfoCharacteristic(): ByteArray {
        val waiter = CompletableDeferred<ByteArray>()
        infoWaiter = waiter
        client.readInfo(platformId)
        return withTimeout(CONNECT_TIMEOUT_MS) { waiter.await() }
    }

    override fun chunkSize(): Int = chunk

    override suspend fun write(value: ByteArray, withResponse: Boolean) {
        val waiter = CompletableDeferred<Boolean>()
        writeWaiter = waiter
        client.writeCharacteristic(platformId, value, withResponse)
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
        client.disconnect(platformId)
    }

    private companion object {
        const val NOTIFY_BUFFER = 256
        const val DEFAULT_CHUNK = 20
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val WRITE_TIMEOUT_MS = 5_000L
    }
}
