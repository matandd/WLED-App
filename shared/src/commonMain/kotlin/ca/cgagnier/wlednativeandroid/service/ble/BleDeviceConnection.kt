package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.Info
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.LinkTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Real-time BLE session. Subscribes to v2 pushes (`state` and `info`) and sends state writes.
 * `{"lv":true}` is not sent: live preview stays on Wi-Fi.
 */
class BleDeviceConnection(
    private val device: Device,
    private val sessions: BleSessionManager,
    private val scope: CoroutineScope,
    private val json: Json = defaultJson,
) : DeviceConnection {
    private val _status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
    override val status: StateFlow<WebsocketStatus> = _status.asStateFlow()

    private val _linkTransport = MutableStateFlow(LinkTransport.BLE)
    override val linkTransport: StateFlow<LinkTransport> = _linkTransport.asStateFlow()

    private val _incomingStateInfo = MutableSharedFlow<DeviceStateInfo>(
        extraBufferCapacity = INCOMING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incomingStateInfo: SharedFlow<DeviceStateInfo> = _incomingStateInfo.asSharedFlow()

    private var connectJob: Job? = null
    private var pushJob: Job? = null
    private var link: BleLink? = null
    private var lastInfo: Info? = null
    private var destroyed = false

    override fun connect() {
        if (destroyed || connectJob?.isActive == true) return
        connectJob = scope.launch {
            _status.value = WebsocketStatus.CONNECTING
            try {
                val opened = sessions.acquire(device)
                link = opened
                pushJob?.cancel()
                pushJob = launch {
                    opened.pushes.collect { emitFrame(it) }
                }
                val reply = opened.request(requestObject(BleRequest.SI, "si"))
                (reply as? JsonObject)?.let { emitFrame(it) }
                _status.value = WebsocketStatus.CONNECTED
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Connect, framing, and protocol failures all mean the link is down.
                Logger.withTag(TAG).d(e) { "BLE connect failed for ${device.address}" }
                _status.value = WebsocketStatus.DISCONNECTED
                releaseQuietly()
            }
        }
    }

    override fun pause() {
        connectJob?.cancel()
        connectJob = null
        pushJob?.cancel()
        pushJob = null
        scope.launch { releaseQuietly() }
        _status.value = WebsocketStatus.DISCONNECTED
    }

    override fun resume() {
        if (!destroyed) connect()
    }

    override fun destroy() {
        destroyed = true
        pause()
    }

    override suspend fun sendState(state: State): Boolean {
        val opened = link ?: return false
        if (_status.value != WebsocketStatus.CONNECTED) return false
        return try {
            val payload = json.encodeToJsonElement(State.serializer(), state).jsonObject
            val reply = opened.request(payload)
            val obj = reply as? JsonObject ?: return false
            if (obj.errorCode() != null) return false
            if (obj.containsKey(BleRequest.STATE_KEY)) emitFrame(obj)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Logger.withTag(TAG).d(e) { "BLE state write failed" }
            false
        }
    }

    private fun emitFrame(obj: JsonObject) {
        val stateElement = obj[BleRequest.STATE_KEY] ?: return
        val infoElement = obj[BleRequest.INFO_KEY]
        val state = json.decodeFromJsonElement(State.serializer(), stateElement)
        val info = infoElement?.let { json.decodeFromJsonElement(Info.serializer(), it) } ?: lastInfo
        if (info == null) return
        lastInfo = info
        _incomingStateInfo.tryEmit(DeviceStateInfo(state, info))
    }

    private suspend fun releaseQuietly() {
        link = null
        try {
            sessions.release(device)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Closing a link that already dropped should not surface to the UI.
            Logger.withTag(TAG).d(e) { "BLE release failed" }
        }
    }

    private companion object {
        const val TAG = "BleDeviceConnection"
        const val INCOMING_BUFFER = 32
    }
}
