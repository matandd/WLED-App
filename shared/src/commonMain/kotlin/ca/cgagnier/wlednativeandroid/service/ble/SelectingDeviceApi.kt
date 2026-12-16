package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.canUseBle
import ca.cgagnier.wlednativeandroid.model.hasNetworkAddress
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceConfig
import ca.cgagnier.wlednativeandroid.model.wledapi.Info
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.api.ApiResponse
import ca.cgagnier.wlednativeandroid.service.api.DeviceApi
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Wi-Fi first. JSON reads and state posts fall back to BLE. Firmware upload stays on Wi-Fi:
 * the v2 tunnel answers 403 for `/update`.
 */
class SelectingDeviceApi(
    private val device: Device,
    private val http: DeviceApi,
    private val ble: BleDeviceApi,
    private val probeMs: Long = BleJsonProtocol.WIFI_PROBE_MS,
) : DeviceApi {
    @Throws(Exception::class)
    override suspend fun getInfo(): ApiResponse<Info> = preferWifi(
        httpCall = { http.getInfo() },
        bleCall = { ble.getInfo() },
    )

    @Throws(Exception::class)
    override suspend fun getConfig(): ApiResponse<DeviceConfig> = preferWifi(
        httpCall = { http.getConfig() },
        bleCall = { ble.getConfig() },
    )

    @Throws(Exception::class)
    override suspend fun postJson(state: JsonPost): ApiResponse<State> = preferWifi(
        httpCall = { http.postJson(state) },
        bleCall = { ble.postJson(state) },
    )

    @Throws(Exception::class)
    override suspend fun updateDevice(
        fileData: ByteArray,
        fileName: String,
        skipValidation: Boolean,
    ): ApiResponse<String> = http.updateDevice(fileData, fileName, skipValidation)

    private suspend fun <T> preferWifi(
        httpCall: suspend () -> ApiResponse<T>,
        bleCall: suspend () -> ApiResponse<T>,
    ): ApiResponse<T> {
        if (!device.canUseBle()) return httpCall()
        if (!device.hasNetworkAddress()) return bleCall()
        val httpResult = runWifi(httpCall)
        if (httpResult != null && httpResult.isSuccessful && httpResult.body != null) return httpResult
        return try {
            bleCall()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            httpResult ?: throw e
        }
    }

    private suspend fun <T> runWifi(httpCall: suspend () -> ApiResponse<T>): ApiResponse<T>? = try {
        withTimeout(probeMs) { httpCall() }
    } catch (e: TimeoutCancellationException) {
        Logger.withTag("SelectingDeviceApi").d { "Wi-Fi probe timed out: ${e.message}" }
        null
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // Unreachable host, TLS, and malformed JSON are reasons to try BLE.
        Logger.withTag("SelectingDeviceApi").d(e) { "Wi-Fi probe failed" }
        null
    }
}

class BleDeviceApi(
    private val device: Device,
    private val gateway: BleRequestGateway,
    private val json: Json = defaultJson,
    private val timeoutMs: Long = BleJsonProtocol.REQUEST_TIMEOUT_MS,
) : DeviceApi {
    @Throws(Exception::class)
    override suspend fun getInfo(): ApiResponse<Info> =
        readObject(BleRequest.INFO, BleRequest.INFO_KEY, Info.serializer())

    @Throws(Exception::class)
    override suspend fun getConfig(): ApiResponse<DeviceConfig> {
        val reply = request(requestObject(BleRequest.CFG, BleRequest.CFG))
        val error = reply.errorCode()
        if (error != null) return errorResponse(error, reply)
        return ApiResponse(code = HTTP_OK, body = json.decodeFromJsonElement(DeviceConfig.serializer(), reply))
    }

    @Throws(Exception::class)
    override suspend fun postJson(state: JsonPost): ApiResponse<State> {
        val payload = json.encodeToJsonElement(JsonPost.serializer(), state).jsonObject
        val reply = request(payload)
        val error = reply.errorCode()
        if (error != null) return errorResponse(error, reply)
        val stateElement = reply[BleRequest.STATE_KEY]
        if (stateElement != null) {
            return ApiResponse(code = HTTP_OK, body = json.decodeFromJsonElement(State.serializer(), stateElement))
        }
        if (reply["success"]?.let { it.toString() == "true" } == true) {
            return readObject(BleRequest.STATE, BleRequest.STATE_KEY, State.serializer())
        }
        return ApiResponse(code = HTTP_OK, errorBody = reply.toString())
    }

    @Throws(Exception::class)
    override suspend fun updateDevice(
        fileData: ByteArray,
        fileName: String,
        skipValidation: Boolean,
    ): ApiResponse<String> = throw BleUnavailableException("Firmware update stays on Wi-Fi")

    private suspend fun <T> readObject(
        rq: String,
        key: String,
        serializer: kotlinx.serialization.KSerializer<T>,
    ): ApiResponse<T> {
        val reply = request(requestObject(rq, rq))
        val error = reply.errorCode()
        if (error != null) return errorResponse(error, reply)
        val element = reply[key] ?: reply
        return ApiResponse(code = HTTP_OK, body = json.decodeFromJsonElement(serializer, element))
    }

    private suspend fun request(body: JsonObject): JsonObject {
        val element = gateway.request(device, body, timeoutMs)
        return element as? JsonObject ?: throw BleFramingException("expected a JSON object")
    }

    private fun <T> errorResponse(code: Int, reply: JsonObject): ApiResponse<T> = ApiResponse(
        code = httpStatus(code),
        errorBody = reply.toString(),
    )

    private fun httpStatus(code: Int): Int = when (code) {
        BleJsonError.BAD_JSON -> HTTP_BAD_REQUEST
        BleJsonError.UNKNOWN_RQ -> HTTP_NOT_IMPLEMENTED
        BleJsonError.OVERSIZE, BleJsonError.TOO_BIG -> HTTP_PAYLOAD_TOO_LARGE
        BleJsonError.BUSY, BleJsonError.JSON_BUFFER -> HTTP_UNAVAILABLE
        else -> HTTP_SERVER_ERROR
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_PAYLOAD_TOO_LARGE = 413
        const val HTTP_SERVER_ERROR = 500
        const val HTTP_UNAVAILABLE = 503
        const val HTTP_NOT_IMPLEMENTED = 501
    }
}
