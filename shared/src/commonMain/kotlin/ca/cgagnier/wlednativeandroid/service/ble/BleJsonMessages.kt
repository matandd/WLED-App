package ca.cgagnier.wlednativeandroid.service.ble

import co.touchlab.kermit.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * One inbound JSON document after framing, before page assembly.
 *
 * Pushes are `{"state","info"}` with no `rid` (protocol v2; the same object `/ws` broadcasts).
 * `rq` `fxdata` is a bare array and cannot echo `rid`, so it matches the single request in flight.
 * `eff` and `pal` stay wrapped as `{"effects":[...]}` and `{"palettes":[...]}`.
 */
sealed class BleInbound {
    data class Push(val body: JsonObject) : BleInbound()
    data class Reply(val body: JsonElement) : BleInbound()
    data class Page(val body: JsonObject) : BleInbound()
}

fun JsonElement.classifyInbound(): BleInbound {
    if (this is JsonArray) return BleInbound.Reply(this)
    if (this !is JsonObject) return BleInbound.Reply(this)
    if (isPagedEnvelope()) return BleInbound.Page(this)
    if (isStatePush()) return BleInbound.Push(this)
    return BleInbound.Reply(this)
}

fun JsonObject.errorCode(): Int? = this[BleRequest.ERROR]?.jsonPrimitive?.intOrNull

fun JsonObject.ridOrNull(): String? = this[BleRequest.RID]?.jsonPrimitive?.contentOrNull

fun JsonObject.isStatePush(): Boolean {
    if (containsKey(BleRequest.RID) || containsKey(BleRequest.ERROR)) return false
    if (containsKey(BleRequest.BODY_BASE64)) return false
    return containsKey(BleRequest.STATE_KEY)
}

/** `rq` `net` answers `{"networks":[]}` while a scan is starting. Ask again. */
fun JsonObject.isPendingNetworkScan(): Boolean {
    val networks = this[BleRequest.NETWORKS] ?: return false
    return networks is JsonArray && networks.isEmpty()
}

fun requestObject(rq: String, rid: String, page: Int? = null): JsonObject = buildJsonObject {
    put(BleRequest.RQ, rq)
    put(BleRequest.RID, rid)
    if (page != null) put(BleRequest.PAGE, page)
}

fun JsonObject.withRid(rid: String): JsonObject {
    if (ridOrNull() != null) return this
    return JsonObject(this + (BleRequest.RID to JsonPrimitive(rid)))
}

/**
 * Joins v2 paged envelopes (`b64`, `off`, `more`) into the JSON document a single reply would
 * have been. A tunnel body that is not JSON is returned as the last envelope so a later phase
 * can read the bytes; phase 1 JSON reads parse.
 */
@OptIn(ExperimentalEncodingApi::class)
class BlePageAssembler(private val json: Json = Json { ignoreUnknownKeys = true }) {
    private val pages = mutableListOf<PageChunk>()

    private var tunnelStatus: Int? = null
    private var tunnelType: String? = null

    fun reset() {
        pages.clear()
        tunnelStatus = null
        tunnelType = null
    }

    fun accept(page: JsonObject): JsonElement? {
        page[BleRequest.STATUS]?.jsonPrimitive?.intOrNull?.let { tunnelStatus = it }
        page[BleRequest.CONTENT_TYPE]?.jsonPrimitive?.contentOrNull?.let { tunnelType = it }
        pages += PageChunk(
            offset = page[BleRequest.OFFSET]?.jsonPrimitive?.intOrNull ?: 0,
            more = page[BleRequest.MORE]?.jsonPrimitive?.booleanOrNull == true,
            bytes = decodePage(page),
        )
        if (pages.last().more) return null
        val bytes = pages.sortedBy { it.offset }.fold(ByteArray(0)) { acc, chunk -> acc.concat(chunk.bytes) }
        val status = tunnelStatus
        val type = tunnelType
        pages.clear()
        tunnelStatus = null
        tunnelType = null
        val text = bytes.decodeToString()
        if (text.isEmpty()) return page
        return try {
            json.parseToJsonElement(text)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Tunnel pages can be HTML, CSS, or JS. Hand the bytes back with the HTTP status.
            Logger.withTag("BlePageAssembler").d(e) { "Paged BLE body is not JSON" }
            buildJsonObject {
                put(BleRequest.STATUS, status ?: HTTP_OK)
                put(BleRequest.CONTENT_TYPE, type ?: "text/plain")
                put(BleRequest.BODY, text)
            }
        }
    }

    private fun decodePage(page: JsonObject): ByteArray {
        val encoded = page[BleRequest.BODY_BASE64]?.jsonPrimitive?.contentOrNull ?: return ByteArray(0)
        return Base64.decode(encoded)
    }

    private data class PageChunk(val offset: Int, val more: Boolean, val bytes: ByteArray)

    private companion object {
        const val HTTP_OK = 200
    }
}

private fun JsonObject.isPagedEnvelope(): Boolean = containsKey(BleRequest.BODY_BASE64)

private fun ByteArray.concat(other: ByteArray): ByteArray {
    if (isEmpty()) return other
    if (other.isEmpty()) return this
    val next = ByteArray(size + other.size)
    copyInto(next)
    other.copyInto(next, destinationOffset = size)
    return next
}
