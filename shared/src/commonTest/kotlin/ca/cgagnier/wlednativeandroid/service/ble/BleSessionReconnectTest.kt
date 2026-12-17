package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BleSessionReconnectTest {
    @Test
    fun failedWriteDropsTheLinkSoTheNextRequestReconnects() = runTest {
        var opens = 0
        val peripheral = FlakyPeripheral()
        val central = object : BleCentral {
            override val sightings: Flow<BleSighting> = MutableSharedFlow()
            override fun startScan() = Unit
            override fun stopScan() = Unit
            override suspend fun open(platformId: String): BlePeripheral {
                opens++
                return peripheral
            }

            override suspend fun readInfo(platformId: String): ByteArray = ByteArray(0)
        }
        val sessions = BleSessionManager(BleCentralProvider().also { it.central = central }, this, defaultJson)
        val device = Device(
            macAddress = "a1b2c3d4e5f6",
            address = "192.168.1.9",
            bleIdAndroid = "AA:BB:CC:DD:EE:FF",
            bleIdIos = "AA:BB:CC:DD:EE:FF",
            bleCapable = true,
        )
        assertFailsWith<BleUnavailableException> {
            sessions.request(device, buildJsonObject { put("rq", "si") }, TIMEOUT_MS)
        }
        val reply = sessions.request(device, buildJsonObject { put("rq", "si") }, TIMEOUT_MS)
        assertEquals(2, opens)
        assertEquals("true", reply.jsonObject["state"]?.jsonObject?.get("on").toString())
    }

    private companion object {
        const val TIMEOUT_MS = 1_000L
    }
}

private class FlakyPeripheral : BlePeripheral {
    private var writes = 0
    private val reassembler = BleReassembler()
    private val incoming = MutableSharedFlow<ByteArray>(replay = 8, extraBufferCapacity = 8)
    override val notifications: Flow<ByteArray> = incoming
    override fun chunkSize(): Int = 180

    override suspend fun write(value: ByteArray, withResponse: Boolean) {
        writes++
        if (writes == 1) throw BleUnavailableException("Bluetooth disconnected")
        val message = reassembler.feed(value) ?: return
        val request = defaultJson.parseToJsonElement(message.decodeToString()).jsonObject
        val rid = request["rid"]?.toString()?.trim('"') ?: "x"
        val reply = """{"state":{"on":true},"rid":"$rid"}"""
        for (chunk in BleJsonFraming.frame(reply.encodeToByteArray(), chunkSize())) {
            incoming.tryEmit(chunk)
        }
    }

    override suspend fun close() = Unit
}
