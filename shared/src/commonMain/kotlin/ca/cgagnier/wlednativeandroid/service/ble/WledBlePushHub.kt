package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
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
            try {
                sessions.rawPushes(device).collect { frame ->
                    val text = json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), frame)
                    listener.onPush(text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // A dropped BLE link must not escape this launch: uncaught exceptions abort the app on iOS.
                Logger.withTag("WledBlePushHub").d(e) { "BLE push stream ended for " + device.macAddress }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
