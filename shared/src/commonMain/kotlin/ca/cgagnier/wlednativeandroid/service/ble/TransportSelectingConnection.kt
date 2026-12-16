package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.canUseBle
import ca.cgagnier.wlednativeandroid.model.hasNetworkAddress
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.LinkTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One [DeviceConnection] that tries the WebSocket first and falls back to BLE.
 * Wi-Fi keeps retrying in the background and takes the link back when it connects.
 * Live preview stays on the WebSocket; this connection never sends it over BLE.
 */
class TransportSelectingConnection(
    private val device: Device,
    private val wifi: DeviceConnection,
    private val ble: DeviceConnection,
    parentScope: CoroutineScope,
    private val wifiProbeMs: Long = BleJsonProtocol.WIFI_PROBE_MS,
) : DeviceConnection {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private val _status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
    override val status: StateFlow<WebsocketStatus> = _status.asStateFlow()

    private val _linkTransport = MutableStateFlow(LinkTransport.WIFI)
    override val linkTransport: StateFlow<LinkTransport> = _linkTransport.asStateFlow()

    private val _incomingStateInfo = MutableSharedFlow<DeviceStateInfo>(
        extraBufferCapacity = INCOMING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incomingStateInfo: SharedFlow<DeviceStateInfo> = _incomingStateInfo.asSharedFlow()

    private var probeElapsed = false
    private var probeJob: Job? = null
    private var started = false
    private var destroyed = false

    init {
        scope.launch { wifi.status.collect { evaluate() } }
        scope.launch { ble.status.collect { evaluate() } }
        scope.launch {
            wifi.incomingStateInfo.collect { frame ->
                if (_linkTransport.value != LinkTransport.BLE) _incomingStateInfo.emit(frame)
            }
        }
        scope.launch {
            ble.incomingStateInfo.collect { frame ->
                if (_linkTransport.value == LinkTransport.BLE) _incomingStateInfo.emit(frame)
            }
        }
    }

    override fun connect() {
        if (destroyed) return
        started = true
        wifi.connect()
        probeJob?.cancel()
        probeElapsed = !device.hasNetworkAddress()
        if (!probeElapsed) {
            probeJob = scope.launch {
                delay(wifiProbeMs)
                probeElapsed = true
                evaluate()
            }
        }
        evaluate()
    }

    override fun pause() {
        probeJob?.cancel()
        started = false
        wifi.pause()
        ble.pause()
        _status.value = WebsocketStatus.DISCONNECTED
    }

    override fun resume() {
        if (!destroyed) connect()
    }

    override fun destroy() {
        destroyed = true
        probeJob?.cancel()
        wifi.destroy()
        ble.destroy()
        scope.cancel()
    }

    override suspend fun sendState(state: State): Boolean = when (_linkTransport.value) {
        LinkTransport.WIFI ->
            if (wifi.status.value == WebsocketStatus.CONNECTED) wifi.sendState(state) else false

        LinkTransport.BLE ->
            if (ble.status.value == WebsocketStatus.CONNECTED) ble.sendState(state) else false
    }

    private fun evaluate() {
        if (destroyed) return
        val decision = decideTransport(
            wifi = wifi.status.value,
            ble = ble.status.value,
            bleAllowed = device.canUseBle(),
            probeElapsed = probeElapsed,
        )
        _linkTransport.value = decision.active ?: LinkTransport.WIFI
        _status.value = decision.reportedStatus
        if (decision.stopBle) ble.pause()
        if (decision.startBle && started) ble.connect()
    }

    private companion object {
        const val INCOMING_BUFFER = 64
    }
}
