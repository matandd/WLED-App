package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WledWebRouterTest {
    @Test
    fun rootPageIsTheBundledIndex() {
        val decision = WledWebRouter.decide("GET", "/")
        assertEquals(WledRouteDecision.BUNDLED, decision.kind)
        assertEquals("index.htm", decision.fileName)
        assertEquals("text/html", decision.mimeType)
    }

    @Test
    fun paletteAndEffectReadsUseWrappedRqValues() {
        assertEquals(BleRequest.PALETTES, WledWebRouter.decide("GET", "/json/palettes").rq)
        assertEquals(BleRequest.EFFECTS, WledWebRouter.decide("GET", "/json/effects").rq)
        assertEquals(BleRequest.FXDATA, WledWebRouter.decide("GET", "/json/fxdata").rq)
    }

    @Test
    fun palettePreviewCarriesThePage() {
        val decision = WledWebRouter.decide("GET", "/json/palx?page=3")
        assertEquals(BleRequest.PALX, decision.rq)
        assertEquals(3, decision.page)
    }

    @Test
    fun presetsFileUsesTheHttpTunnel() {
        val decision = WledWebRouter.decide("GET", "/presets.json")
        assertEquals(WledRouteDecision.TUNNEL, decision.kind)
        assertEquals("/presets.json", decision.tunnelPath)
    }

    @Test
    fun editPageIsBundledAndEditQueriesAreTunneled() {
        assertEquals("edit.htm", WledWebRouter.decide("GET", "/edit").fileName)
        val query = WledWebRouter.decide("GET", "/edit?func=edit&path=/version-info.json")
        assertEquals(WledRouteDecision.TUNNEL, query.kind)
        assertEquals("/edit?func=edit&path=/version-info.json", query.tunnelPath)
    }

    @Test
    fun firmwareUploadStaysOnWifi() {
        assertEquals(WledRouteDecision.WIFI_ONLY, WledWebRouter.decide("POST", "/update").kind)
        assertEquals(WledRouteDecision.WIFI_ONLY, WledWebRouter.decide("POST", "/upload").kind)
        assertEquals(WledRouteDecision.BUNDLED, WledWebRouter.decide("GET", "/update").kind)
    }

    @Test
    fun shimIsInsertedAtTheStartOfHead() {
        val html = injectWledBleShim("<head><script>page()</script></head>", "active()")
        assertTrue(html.startsWith("<head><script>active()</script>"))
    }

    @Test
    fun jsStringLiteralEscapesQuotesAndNewlines() {
        assertEquals("\"a\\\\b\\\"c\\n\\u003c\"", jsStringLiteral("a\\b\"c\n<"))
    }
}

class WledBlePageClientTest {
    @Test
    fun effectsReplyIsUnwrappedToTheHttpArray() = runTest {
        val gateway = ScriptGateway { body ->
            assertEquals(BleRequest.EFFECTS, body["rq"]?.toString()?.trim('"'))
            buildJsonObject {
                put("effects", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("Solid")) })
                put("rid", "eff")
            }
        }
        val result = WledBlePageClient(gateway).execute(device(), "GET", "/json/effects", null)
        assertEquals(200, result.status)
        assertEquals("[\"Solid\"]", result.body)
    }

    @Test
    fun emptyNetScanIsAskedAgain() = runTest {
        var calls = 0
        val gateway = ScriptGateway {
            calls++
            if (calls == 1) {
                buildJsonObject { put("networks", buildJsonArray { }) }
            } else {
                buildJsonObject {
                    put("networks", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("home")) })
                }
            }
        }
        val client = WledBlePageClient(gateway, netAttempts = 3, netDelayMs = 0)
        val result = client.execute(device(), "GET", "/json/net", null)
        assertEquals(2, calls)
        assertTrue(result.body.contains("home"))
    }

    @Test
    fun tunnelPreservesStatusAndBody() = runTest {
        val gateway = ScriptGateway {
            buildJsonObject {
                put("rid", "10")
                put("st", 200)
                put("ct", "application/json")
                put("b", "{\"0\":{}}")
            }
        }
        val result = WledBlePageClient(gateway).execute(device(), "GET", "/presets.json", null)
        assertEquals(200, result.status)
        assertEquals("application/json", result.mimeType)
        assertEquals("{\"0\":{}}", result.body)
    }

    @Test
    fun disconnectIsAnHttpErrorInsteadOfAThrownException() = runTest {
        val gateway = ScriptGateway { throw BleUnavailableException("Bluetooth disconnected") }
        val result = WledBlePageClient(gateway).execute(device(), "GET", "/json/si", null)
        assertEquals(502, result.status)
    }

    @Test
    fun missingSkinStylesheetIsEmptyCss() = runTest {
        val gateway = ScriptGateway {
            buildJsonObject {
                put("st", 404)
                put("ct", "text/plain")
                put("b", "not found")
            }
        }
        val result = WledBlePageClient(gateway).execute(device(), "GET", "/skin.css", null)
        assertEquals(200, result.status)
        assertEquals("text/css", result.mimeType)
        assertEquals("", result.body)
    }

    @Test
    fun livePreviewWebsocketSendIsNotForwarded() = runTest {
        var calls = 0
        val gateway = ScriptGateway {
            calls++
            buildJsonObject { put("success", true) }
        }
        val result = WledBlePageClient(gateway).websocketSend(device(), """{"lv":true}""")
        assertEquals(0, calls)
        assertEquals(204, result.status)
    }

    private fun device() = Device(macAddress = "a1b2c3d4e5f6", address = "192.168.1.9")
}

private class ScriptGateway(private val handler: (JsonObject) -> JsonElement) : BleRequestGateway {
    @Throws(BleUnavailableException::class, BleTimeoutException::class, CancellationException::class)
    override suspend fun request(device: Device, body: JsonObject, timeoutMs: Long): JsonElement = handler(body)

    override suspend fun readInfoSummary(platformId: String): BleInfoSummary = error("unused")
}

private typealias JsonElement = kotlinx.serialization.json.JsonElement
