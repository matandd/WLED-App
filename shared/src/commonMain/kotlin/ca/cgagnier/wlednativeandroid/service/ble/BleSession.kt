package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.platformBleId
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

data class BleSighting(val platformId: String, val name: String?, val rssi: Int)

/**
 * Unframed INFO characteristic. `leds` is a count, not the `/json/info` leds object.
 * `feat` lists protocol v2 additions such as `si-push` and `http`.
 */
@Serializable
data class BleInfoSummary(
    val pv: Int = 1,
    val name: String = "",
    val ver: String? = null,
    val leds: Int? = null,
    val mac: String = "",
    val maxrx: Int? = null,
    val maxtx: Int? = null,
    val feat: List<String> = emptyList(),
)

interface BleCentral {
    val sightings: Flow<BleSighting>
    fun startScan()
    fun stopScan()
    suspend fun open(platformId: String): BlePeripheral
    suspend fun readInfo(platformId: String): ByteArray
}

object NoOpBleCentral : BleCentral {
    override val sightings: Flow<BleSighting> = emptyFlow()
    override fun startScan() = Unit
    override fun stopScan() = Unit
    override suspend fun open(platformId: String): BlePeripheral =
        throw BleUnavailableException("Bluetooth is not available")

    override suspend fun readInfo(platformId: String): ByteArray =
        throw BleUnavailableException("Bluetooth is not available")
}

/** Set by each platform before connections start. Read on each call so registration can be late. */
class BleCentralProvider {
    @Volatile
    var central: BleCentral = NoOpBleCentral
}

interface BleRequestGateway {
    suspend fun request(device: Device, body: JsonObject, timeoutMs: Long): JsonElement
    suspend fun readInfoSummary(platformId: String): BleInfoSummary

    object Unavailable : BleRequestGateway {
        override suspend fun request(device: Device, body: JsonObject, timeoutMs: Long): JsonElement =
            throw BleUnavailableException("Bluetooth is not available")

        override suspend fun readInfoSummary(platformId: String): BleInfoSummary =
            throw BleUnavailableException("Bluetooth is not available")
    }
}

/**
 * One GATT link per peripheral, shared by native cards and one-shot API calls.
 * The firmware allows a single BLE client.
 */
class BleSessionManager(
    private val centralProvider: BleCentralProvider,
    private val scope: CoroutineScope,
    private val json: Json = defaultJson,
) : BleRequestGateway {
    private val mutex = Mutex()
    private val sessions = mutableMapOf<String, LiveSession>()

    suspend fun acquire(device: Device): BleLink {
        val platformId = device.platformBleId()
            ?: throw BleUnavailableException("Device ${device.macAddress} has no BLE id")
        return mutex.withLock {
            val existing = sessions[platformId]
            if (existing != null) {
                existing.leases++
                existing.link
            } else {
                val peripheral = centralProvider.central.open(platformId)
                val link = BleLink(peripheral, scope, json)
                link.start()
                sessions[platformId] = LiveSession(link, peripheral, leases = 1)
                link
            }
        }
    }

    suspend fun release(device: Device) {
        val platformId = device.platformBleId() ?: return
        val closing = mutex.withLock {
            val session = sessions[platformId] ?: return
            session.leases--
            if (session.leases > 0) {
                null
            } else {
                sessions.remove(platformId)
                session
            }
        }
        closing?.link?.close()
        closing?.peripheral?.close()
    }

    override suspend fun request(device: Device, body: JsonObject, timeoutMs: Long): JsonElement {
        val link = acquire(device)
        return try {
            link.request(body, timeoutMs)
        } finally {
            release(device)
        }
    }

    fun rawPushes(device: Device): Flow<JsonObject> = flow {
        val link = acquire(device)
        try {
            link.pushes.collect { emit(it) }
        } finally {
            release(device)
        }
    }

    override suspend fun readInfoSummary(platformId: String): BleInfoSummary {
        val bytes = centralProvider.central.readInfo(platformId)
        return json.decodeFromString(BleInfoSummary.serializer(), bytes.decodeToString())
    }

    private class LiveSession(val link: BleLink, val peripheral: BlePeripheral, var leases: Int)
}
