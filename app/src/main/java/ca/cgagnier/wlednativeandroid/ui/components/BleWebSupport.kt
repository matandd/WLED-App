package ca.cgagnier.wlednativeandroid.ui.components

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.ble.BleSessionManager
import ca.cgagnier.wlednativeandroid.service.ble.WledBlePageClient
import ca.cgagnier.wlednativeandroid.service.ble.WledRouteDecision
import ca.cgagnier.wlednativeandroid.service.ble.WledWebRouter
import ca.cgagnier.wlednativeandroid.service.ble.injectWledBleShim
import ca.cgagnier.wlednativeandroid.service.ble.jsStringLiteral
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream

/**
 * Serves the bundled WLED UI and answers device fetches while the WebView is on BLE.
 * Wi-Fi loads are left to the WebView. Android cannot see POST bodies in
 * [android.webkit.WebViewClient.shouldInterceptRequest], so the injected shim sends those.
 */
internal class BleWebSupport(context: Context) {
    private val assets = context.applicationContext.assets
    private val shim: String = assets.open("wled-ui/shim.js").bufferedReader().use { it.readText() }
    private val pageClient: WledBlePageClient = GlobalContext.get().get()
    private val sessions: BleSessionManager = GlobalContext.get().get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    var device: Device? = null
    var enabled: Boolean = false

    fun install(webView: WebView) {
        webView.addJavascriptInterface(JsApi(webView), "WledBleNative")
    }

    fun pushes(): Flow<kotlinx.serialization.json.JsonObject>? {
        val current = device ?: return null
        if (!enabled) return null
        return sessions.rawPushes(current)
    }

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val current = device ?: return null
        val uri = request.url ?: return null
        if (!enabled || !isDeviceHost(uri, current)) return null
        if (request.method != "GET" && request.method != "HEAD") return null
        val path = pathAndQuery(uri)
        val decision = WledWebRouter.decide(request.method, path)
        return when (decision.kind) {
            WledRouteDecision.BUNDLED -> bundled(decision)

            WledRouteDecision.WIFI_ONLY -> bytes(HTTP_FORBIDDEN, "text/plain", "Wi-Fi only".encodeToByteArray())

            WledRouteDecision.JSON, WledRouteDecision.TUNNEL, WledRouteDecision.STATE ->
                runBlockingResult(current, request.method, path, null)

            else -> bytes(HTTP_NOT_FOUND, "text/plain", "Not found".encodeToByteArray())
        }
    }

    private fun bundled(decision: WledRouteDecision): WebResourceResponse {
        val name = decision.fileName ?: return bytes(HTTP_NOT_FOUND, "text/plain", "Not found".encodeToByteArray())
        val raw = assets.open("wled-ui/16.0.1/$name").use { it.readBytes() }
        val body = if (decision.mimeType == "text/html") {
            injectWledBleShim(raw.decodeToString(), "window.__wledBleActive=true;\n$shim").encodeToByteArray()
        } else {
            raw
        }
        return bytes(HTTP_OK, decision.mimeType, body)
    }

    private fun runBlockingResult(device: Device, method: String, path: String, body: String?): WebResourceResponse {
        val result = kotlinx.coroutines.runBlocking {
            pageClient.execute(device, method, path, body)
        }
        return bytes(result.status, result.mimeType, result.body.encodeToByteArray())
    }

    private fun bytes(status: Int, mime: String, body: ByteArray): WebResourceResponse = WebResourceResponse(
        mime,
        "utf-8",
        status,
        if (status == HTTP_OK) "OK" else "BLE",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(body),
    )

    private fun isDeviceHost(uri: Uri, device: Device): Boolean {
        val host = uri.host ?: return false
        if (host.equals(device.address, ignoreCase = true)) return true
        val mac = device.macAddress.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        return host.equals("$mac.ble.wled", ignoreCase = true)
    }

    private fun pathAndQuery(uri: Uri): String {
        val path = uri.encodedPath ?: "/"
        val query = uri.encodedQuery
        return if (query.isNullOrEmpty()) path else "$path?$query"
    }

    private inner class JsApi(private val webView: WebView) {
        @JavascriptInterface
        fun request(id: Int, method: String, url: String, body: String) {
            val current = device ?: return
            if (!enabled) return
            scope.launch {
                val path = pathAndQuery(Uri.parse(url))
                val result = if (method.equals("WS", ignoreCase = true)) {
                    pageClient.websocketSend(current, body)
                } else {
                    pageClient.execute(current, method, path, body)
                }
                val js = "window.__wledBleDone($id,${result.status}," +
                    "${jsStringLiteral(result.mimeType)},${jsStringLiteral(result.body)})"
                main.post { webView.evaluateJavascript(js, null) }
            }
        }
    }
}

internal fun pushJavaScript(json: String): String = "window.__wledBlePush(${jsStringLiteral(json)})"

private const val HTTP_OK = 200
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
