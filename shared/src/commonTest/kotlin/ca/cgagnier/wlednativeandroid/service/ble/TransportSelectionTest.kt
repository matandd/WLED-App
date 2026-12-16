package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.LinkTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TransportSelectionTest {
    @Test
    fun wifiStaysSelectedWhenItConnects() = runTest {
        val wifi = FakeTransportConnection()
        wifi.onConnect = { wifi.setStatus(WebsocketStatus.CONNECTED) }
        val harness = harness(wifi)
        try {
            harness.connection.connect()
            advanceUntilIdle()
            assertEquals(WebsocketStatus.CONNECTED, harness.connection.status.value)
            assertEquals(LinkTransport.WIFI, harness.connection.linkTransport.value)
            assertTrue(harness.connection.sendState(State(isOn = true)))
            assertEquals(1, wifi.sent)
            assertEquals(0, harness.peripheral.completedRequests)
        } finally {
            harness.connection.destroy()
            advanceUntilIdle()
        }
    }

    @Test
    fun bleIsUsedAfterTheWifiProbeFails() = runTest {
        val wifi = FakeTransportConnection()
        wifi.onConnect = { wifi.setStatus(WebsocketStatus.CONNECTING) }
        val harness = harness(wifi)
        try {
            harness.connection.connect()
            advanceUntilIdle()
            assertEquals(WebsocketStatus.CONNECTED, harness.connection.status.value)
            assertEquals(LinkTransport.BLE, harness.connection.linkTransport.value)
            assertTrue(harness.peripheral.completedRequests > 0)
            assertTrue(harness.connection.sendState(State(brightness = 40)))
            assertEquals(0, wifi.sent)
        } finally {
            harness.connection.destroy()
            advanceUntilIdle()
        }
    }

    @Test
    fun wifiTakesTheLinkBack() = runTest {
        val wifi = FakeTransportConnection()
        wifi.onConnect = { wifi.setStatus(WebsocketStatus.CONNECTING) }
        val harness = harness(wifi)
        try {
            harness.connection.connect()
            advanceUntilIdle()
            assertEquals(LinkTransport.BLE, harness.connection.linkTransport.value)
            wifi.setStatus(WebsocketStatus.CONNECTED)
            advanceUntilIdle()
            assertEquals(LinkTransport.WIFI, harness.connection.linkTransport.value)
            assertEquals(WebsocketStatus.CONNECTED, harness.connection.status.value)
            assertTrue(harness.connection.sendState(State(isOn = false)))
            assertEquals(1, wifi.sent)
        } finally {
            harness.connection.destroy()
            advanceUntilIdle()
        }
    }

    @Test
    fun linkRetriesBusyThenAcceptsTheReply() = runTest {
        val peripheral = FakeBlePeripheral(repliesBeforeSuccess = 1)
        val provider = BleCentralProvider().also { it.central = SinglePeripheralCentral(peripheral) }
        val sessions = BleSessionManager(provider, this, defaultJson)
        val device = bleDevice()
        val link = sessions.acquire(device)
        try {
            val reply = link.request(buildJsonObject { put("rq", "si") })
            assertEquals("true", reply.jsonObject["state"]?.jsonObject?.get("on").toString())
        } finally {
            sessions.release(device)
        }
    }

    private fun TestScope.harness(wifi: FakeTransportConnection): Harness {
        val peripheral = FakeBlePeripheral()
        val provider = BleCentralProvider().also { it.central = SinglePeripheralCentral(peripheral) }
        val sessions = BleSessionManager(provider, this, defaultJson)
        val device = bleDevice()
        val ble = BleDeviceConnection(device, sessions, this, defaultJson)
        val connection = TransportSelectingConnection(
            device = device,
            wifi = wifi,
            ble = ble,
            parentScope = this,
            wifiProbeMs = 1_500,
        )
        return Harness(connection, peripheral)
    }

    private fun bleDevice() = Device(
        macAddress = "a1b2c3d4e5f6",
        address = "192.168.1.9",
        bleIdAndroid = "AA:BB:CC:DD:EE:FF",
        bleIdIos = "AA:BB:CC:DD:EE:FF",
        bleCapable = true,
    )

    private data class Harness(val connection: TransportSelectingConnection, val peripheral: FakeBlePeripheral)
}

private class SinglePeripheralCentral(private val peripheral: BlePeripheral) : BleCentral {
    override val sightings: Flow<BleSighting> = MutableSharedFlow()
    override fun startScan() = Unit
    override fun stopScan() = Unit
    override suspend fun open(platformId: String): BlePeripheral = peripheral
    override suspend fun readInfo(platformId: String): ByteArray = ByteArray(0)
}

private class FakeBlePeripheral(private val repliesBeforeSuccess: Int = 0) : BlePeripheral {
    var completedRequests: Int = 0
    private var seen = 0
    private val reassembler = BleReassembler()
    private val incoming = MutableSharedFlow<ByteArray>(replay = 8, extraBufferCapacity = 8)

    override val notifications: Flow<ByteArray> = incoming
    override fun chunkSize(): Int = 180

    override suspend fun write(value: ByteArray, withResponse: Boolean) {
        val message = reassembler.feed(value) ?: return
        completedRequests++
        val request = defaultJson.parseToJsonElement(message.decodeToString()).jsonObject
        val rid = request["rid"]?.toString()?.trim('"') ?: "x"
        val reply = if (seen < repliesBeforeSuccess) {
            seen++
            """{"error":2,"rid":"$rid"}"""
        } else {
            """{"state":{"on":true,"bri":10},"info":{"name":"Pendant","leds":{},"wifi":{}},"rid":"$rid"}"""
        }
        for (chunk in BleJsonFraming.frame(reply.encodeToByteArray(), chunkSize())) {
            incoming.tryEmit(chunk)
        }
    }

    override suspend fun close() = Unit
}

private class FakeTransportConnection : DeviceConnection {
    var sent = 0
    var onConnect: () -> Unit = {}
    private val _status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
    override val status: StateFlow<WebsocketStatus> = _status.asStateFlow()
    private val _incomingStateInfo = MutableSharedFlow<DeviceStateInfo>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incomingStateInfo: SharedFlow<DeviceStateInfo> = _incomingStateInfo.asSharedFlow()

    fun setStatus(status: WebsocketStatus) {
        _status.value = status
    }

    override fun connect() {
        onConnect()
    }

    override fun pause() {
        _status.value = WebsocketStatus.DISCONNECTED
    }

    override fun resume() = connect()
    override fun destroy() = pause()
    override suspend fun sendState(state: State): Boolean {
        sent++
        return true
    }
}
