package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.canUseBle
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketClientFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json

/**
 * Builds a WebSocket connection, or a selecting connection when the device has a stored BLE id.
 */
class TransportConnectionFactory(
    private val websockets: WebsocketClientFactory,
    private val sessions: BleSessionManager,
    private val json: Json,
) : DeviceConnectionFactory {
    override fun createConnection(device: Device, scope: CoroutineScope): DeviceConnection {
        val wifi = websockets.createConnection(device, scope)
        if (!device.canUseBle()) return wifi
        val ble = BleDeviceConnection(device, sessions, scope, json)
        return TransportSelectingConnection(device, wifi, ble, scope)
    }
}
