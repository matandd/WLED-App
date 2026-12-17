package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BleJsonMessagesTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun pushIsStateAndInfoWithoutRid() {
        val push = buildJsonObject {
            put("state", buildJsonObject { put("on", true) })
            put("info", buildJsonObject { put("name", "Pendant") })
        }
        assertIs<BleInbound.Push>(push.classifyInbound())
    }

    @Test
    fun stateAndInfoWithRidIsAReply() {
        val reply = buildJsonObject {
            put("state", buildJsonObject { put("on", true) })
            put("info", buildJsonObject { put("name", "Pendant") })
            put("rid", "si")
        }
        assertIs<BleInbound.Reply>(reply.classifyInbound())
    }

    @Test
    fun effectsStayWrapped() {
        val reply = buildJsonObject {
            put("effects", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("Solid")) })
            put("rid", "e")
        }
        assertIs<BleInbound.Reply>(reply.classifyInbound())
        assertTrue(reply.containsKey("effects"))
    }

    @Test
    fun bareArrayIsTheInFlightReply() {
        val fxdata = buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("mode")) }
        assertIs<BleInbound.Reply>(fxdata.classifyInbound())
        assertIs<JsonArray>(fxdata)
    }

    @Test
    fun emptyNetworkListMeansScanAgain() {
        val pending = buildJsonObject { put("networks", buildJsonArray { }) }
        val ready = buildJsonObject {
            put("networks", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("home")) })
        }
        assertTrue(pending.isPendingNetworkScan())
        assertTrue(!ready.isPendingNetworkScan())
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun pagedEnvelopeReassemblesTheJsonDocument() {
        val document = """{"state":{"on":true},"info":{"name":"P","leds":{},"wifi":{}}}"""
        val first = document.encodeToByteArray().copyOfRange(0, 20)
        val second = document.encodeToByteArray().copyOfRange(20, document.length)
        val assembler = BlePageAssembler(json)
        val partial = assembler.accept(
            buildJsonObject {
                put("rid", "10")
                put("off", 0)
                put("more", true)
                put("b64", Base64.encode(first))
            },
        )
        assertNull(partial)
        val done = assembler.accept(
            buildJsonObject {
                put("rid", "10")
                put("off", 20)
                put("more", false)
                put("b64", Base64.encode(second))
            },
        )
        assertEquals(document, done.toString())
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun pagedBodyLargerThan64KiBIsReassembled() {
        val payload = "x".repeat(OVER_64K)
        val document = """{"css":"$payload"}"""
        val bytes = document.encodeToByteArray()
        val split = bytes.size / 2
        val assembler = BlePageAssembler(json)
        assertNull(assembler.accept(page(bytes.copyOfRange(0, split), offset = 0, more = true)))
        val done = assembler.accept(page(bytes.copyOfRange(split, bytes.size), offset = split, more = false))
        val text = done.toString()
        assertTrue(text.contains(payload))
        assertTrue(bytes.size > OVER_64K)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun page(bytes: ByteArray, offset: Int, more: Boolean) = buildJsonObject {
        put("rid", "10")
        put("st", 200)
        put("ct", "application/json")
        put("off", offset)
        put("more", more)
        put("b64", Base64.encode(bytes))
    }

    private companion object {
        const val OVER_64K = 70_000
    }
}
