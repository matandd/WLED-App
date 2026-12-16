package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** Forwards `{state, info}` pushes to the web UI's fake WebSocket. */
interface WledPushListener {
    fun onPush(json: String)
}

class WledBlePushHub(
    private val sessions: BleSessionManager,
    private val scope: CoroutineScope,
    private val json: Json,
) {
    private var job: Job? = null

    fun start(device: Device, listener: WledPushListener) {
        job?.cancel()
        job = scope.launch {
            sessions.rawPushes(device).collect { frame ->
                listener.onPush(json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), frame))
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
