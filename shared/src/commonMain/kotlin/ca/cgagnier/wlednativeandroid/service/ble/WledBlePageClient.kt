package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class WledHttpResult(val status: Int, val mimeType: String, val body: String)

/**
 * Runs one web-UI request over the BLE link. `rq` `net` is asked again when the firmware
 * returns an empty network list because that only means a scan has started.
 */
class WledBlePageClient(
    private val gateway: BleRequestGateway,
    private val json: Json = defaultJson,
    private val netAttempts: Int = NET_ATTEMPTS,
    private val netDelayMs: Long = NET_DELAY_MS,
) {
    suspend fun execute(device: Device, method: String, path: String, body: String?): WledHttpResult {
        val decision = WledWebRouter.decide(method, path)
        return when (decision.kind) {
            WledRouteDecision.JSON -> jsonRead(device, decision)
            WledRouteDecision.STATE -> stateWrite(device, body.orEmpty())
            WledRouteDecision.TUNNEL -> tunnel(device, method, decision.tunnelPath ?: path, body)
            WledRouteDecision.WIFI_ONLY -> text(HTTP_FORBIDDEN, "Wi-Fi only")
            else -> text(HTTP_NOT_FOUND, "Not found")
        }
    }

    suspend fun websocketSend(device: Device, text: String): WledHttpResult {
        val parsed = try {
            json.parseToJsonElement(text)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            return text(HTTP_BAD_REQUEST, e.message ?: "bad json")
        }
        val obj = parsed as? JsonObject ?: return text(HTTP_BAD_REQUEST, "expected object")
        if (isLivePreview(obj)) return text(HTTP_NO_CONTENT, "")
        return stateWrite(device, text)
    }

    private suspend fun jsonRead(device: Device, decision: WledRouteDecision): WledHttpResult {
        val rq = decision.rq ?: return text(HTTP_BAD_REQUEST, "missing rq")
        val element = if (rq == BleRequest.NET) {
            readNet(device)
        } else {
            gateway.request(device, requestObject(rq, rq, decision.page), BleJsonProtocol.REQUEST_TIMEOUT_MS)
        }
        return jsonBody(shapeJsonReply(rq, element))
    }

    private suspend fun readNet(device: Device): JsonElement {
        var last: JsonElement =
            buildJsonObject { put(BleRequest.NETWORKS, buildJsonArray { }) }
        repeat(netAttempts) { attempt ->
            last = gateway.request(
                device,
                requestObject(BleRequest.NET, BleRequest.NET),
                BleJsonProtocol.REQUEST_TIMEOUT_MS,
            )
            val pending = (last as? JsonObject)?.isPendingNetworkScan() == true
            if (!pending || attempt == netAttempts - 1) return last
            delay(netDelayMs)
        }
        return last
    }

    private suspend fun stateWrite(device: Device, body: String): WledHttpResult {
        val parsed = try {
            json.parseToJsonElement(body)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            return text(HTTP_BAD_REQUEST, e.message ?: "bad json")
        }
        val obj = parsed as? JsonObject ?: return text(HTTP_BAD_REQUEST, "expected object")
        val reply = gateway.request(device, obj, BleJsonProtocol.REQUEST_TIMEOUT_MS)
        val error = (reply as? JsonObject)?.errorCode()
        if (error != null) return text(httpStatus(error), reply.toString())
        return jsonBody(shapeJsonReply(BleRequest.STATE, reply))
    }

    private suspend fun tunnel(device: Device, method: String, path: String, body: String?): WledHttpResult {
        val request = buildJsonObject {
            put(BleRequest.RQ, BleRequest.HTTP)
            put(BleRequest.METHOD, method.uppercase())
            put(BleRequest.PATH, path)
            if (!body.isNullOrEmpty()) put(BleRequest.BODY, body)
        }
        val reply = gateway.request(device, request, BleJsonProtocol.REQUEST_TIMEOUT_MS)
        val obj = reply as? JsonObject ?: return jsonBody(reply)
        val error = obj.errorCode()
        if (error != null) return text(httpStatus(error), obj.toString())
        if (obj.isTunnelEnvelope()) {
            val status = obj[BleRequest.STATUS]?.jsonPrimitive?.intOrNull ?: HTTP_OK
            val mime = obj[BleRequest.CONTENT_TYPE]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream"
            val payload = obj[BleRequest.BODY]?.jsonPrimitive?.contentOrNull ?: ""
            return WledHttpResult(status, mime, payload)
        }
        return jsonBody(reply)
    }

    private fun shapeJsonReply(rq: String, element: JsonElement): JsonElement {
        val obj = element as? JsonObject ?: return element
        val unwrapped = when (rq) {
            BleRequest.PALETTES -> obj[BleRequest.PALETTES_KEY]
            BleRequest.EFFECTS -> obj[BleRequest.EFFECTS_KEY]
            BleRequest.STATE, BleRequest.SI, BleRequest.INFO -> obj.without(BleRequest.RID)
            else -> obj.without(BleRequest.RID)
        }
        return unwrapped ?: obj.without(BleRequest.RID)
    }

    private fun jsonBody(element: JsonElement): WledHttpResult =
        WledHttpResult(HTTP_OK, "application/json", json.encodeToString(JsonElement.serializer(), element))

    private fun text(status: Int, body: String) = WledHttpResult(status, "text/plain", body)

    private fun isLivePreview(obj: JsonObject): Boolean {
        if (obj.size != 1 || !obj.containsKey("lv")) return false
        return true
    }

    private fun JsonObject.isTunnelEnvelope(): Boolean {
        val body = this[BleRequest.BODY]
        return containsKey(BleRequest.STATUS) && containsKey(BleRequest.CONTENT_TYPE) && body is JsonPrimitive
    }

    private fun JsonObject.without(key: String): JsonObject = JsonObject(filterKeys { it != key })

    private fun httpStatus(code: Int): Int = when (code) {
        BleJsonError.BAD_JSON -> HTTP_BAD_REQUEST
        BleJsonError.UNKNOWN_RQ -> HTTP_NOT_IMPLEMENTED
        BleJsonError.OVERSIZE, BleJsonError.TOO_BIG -> HTTP_PAYLOAD_TOO_LARGE
        BleJsonError.BUSY, BleJsonError.JSON_BUFFER -> HTTP_UNAVAILABLE
        else -> HTTP_SERVER_ERROR
    }

    private companion object {
        const val NET_ATTEMPTS = 6
        const val NET_DELAY_MS = 500L
        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_PAYLOAD_TOO_LARGE = 413
        const val HTTP_SERVER_ERROR = 500
        const val HTTP_UNAVAILABLE = 503
        const val HTTP_NOT_IMPLEMENTED = 501
    }
}
