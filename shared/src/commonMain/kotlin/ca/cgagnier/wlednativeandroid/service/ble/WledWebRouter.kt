package ca.cgagnier.wlednativeandroid.service.ble

/**
 * Classifies a request the WLED web UI makes.
 *
 * On Android the page is served at the device's own `http://` URL, so localStorage matches
 * Wi-Fi. On iOS, WKWebView cannot intercept http, so the page is `wled-ble://<mac>/`. That
 * origin is stable for the device and is separate from the Wi-Fi `http://` origin.
 *
 * JSON array routes (`palettes`, `effects`) are unwrapped from the object the firmware sends.
 * `fxdata` is already a bare array. File reads use the `rq` `http` tunnel.
 */
data class WledRouteDecision(
    val kind: String,
    val fileName: String? = null,
    val mimeType: String = "application/octet-stream",
    val rq: String? = null,
    val page: Int? = null,
    val tunnelPath: String? = null,
) {
    companion object {
        const val BUNDLED = "bundled"
        const val JSON = "json"
        const val STATE = "state"
        const val TUNNEL = "tunnel"
        const val WIFI_ONLY = "wifi-only"
    }
}

object WledWebRouter {
    fun decide(method: String, rawPath: String): WledRouteDecision {
        val verb = method.uppercase()
        val split = splitQuery(rawPath)
        return wifiOnly(verb, split)
            ?: jsonRoute(verb, split)
            ?: stateOrBundled(verb, split)
            ?: dynamicRoute(verb, split)
    }

    private fun stateOrBundled(verb: String, split: PathQuery): WledRouteDecision? {
        if (verb == "POST" && isStatePath(split.path)) return stateDecision()
        return bundledFile(split)
    }

    private fun dynamicRoute(verb: String, split: PathQuery): WledRouteDecision {
        val allowed = verb == "GET" || verb == "HEAD" || verb == "POST"
        if (!allowed) return WledRouteDecision(kind = WledRouteDecision.WIFI_ONLY, mimeType = "text/plain")
        return tunnel(split)
    }

    private fun wifiOnly(verb: String, split: PathQuery): WledRouteDecision? {
        val postUpdate = split.path == "/update" && verb == "POST"
        val blocked = split.path == "/upload" || postUpdate || split.path == "/updatebootloader"
        if (!blocked) return null
        return WledRouteDecision(kind = WledRouteDecision.WIFI_ONLY, mimeType = "text/plain")
    }

    private fun jsonRoute(verb: String, split: PathQuery): WledRouteDecision? {
        if (verb != "GET" && verb != "HEAD") return null
        val rq = JSON_PATHS[split.path] ?: return null
        val page = if (rq == BleRequest.PALX) queryInt(split.query, "page") else null
        return WledRouteDecision(
            kind = WledRouteDecision.JSON,
            mimeType = "application/json",
            rq = rq,
            page = page,
        )
    }

    private fun bundledFile(split: PathQuery): WledRouteDecision? {
        if (split.path == "/edit" && split.query.isNotEmpty()) return null
        val file = BUNDLED[split.path] ?: return null
        return WledRouteDecision(
            kind = WledRouteDecision.BUNDLED,
            fileName = file,
            mimeType = mimeFor(file),
        )
    }

    private fun tunnel(split: PathQuery): WledRouteDecision {
        val path = if (split.query.isEmpty()) split.path else "${split.path}?${split.query}"
        return WledRouteDecision(
            kind = WledRouteDecision.TUNNEL,
            mimeType = "application/octet-stream",
            tunnelPath = path,
        )
    }

    private fun stateDecision() = WledRouteDecision(
        kind = WledRouteDecision.STATE,
        mimeType = "application/json",
    )

    private fun isStatePath(path: String): Boolean = path == "/json/state" || path == "/json" || path == "/json/si"

    private fun splitQuery(rawPath: String): PathQuery {
        val trimmed = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        val q = trimmed.indexOf('?')
        val pathPart = if (q >= 0) trimmed.substring(0, q) else trimmed
        val query = if (q >= 0) trimmed.substring(q + 1) else ""
        val collapsed = "/" + pathPart.trim('/').trim()
        val path = if (pathPart == "/" || collapsed == "/") "/" else collapsed
        return PathQuery(path, query)
    }

    private fun queryInt(query: String, name: String): Int? = query.split('&').firstNotNullOfOrNull { pair ->
        val bits = pair.split('=', limit = 2)
        if (bits.size == 2 && bits[0] == name) bits[1].toIntOrNull() else null
    }

    private fun mimeFor(file: String): String = when {
        file.endsWith(".htm") || file.endsWith(".html") -> "text/html"
        file.endsWith(".css") -> "text/css"
        file.endsWith(".js") -> "text/javascript"
        file.endsWith(".ico") -> "image/x-icon"
        else -> "application/octet-stream"
    }

    private data class PathQuery(val path: String, val query: String)

    private val JSON_PATHS = mapOf(
        "/json/palettes" to BleRequest.PALETTES,
        "/json/effects" to BleRequest.EFFECTS,
        "/json/fxdata" to BleRequest.FXDATA,
        "/json/si" to BleRequest.SI,
        "/json/info" to BleRequest.INFO,
        "/json/state" to BleRequest.STATE,
        "/json/cfg" to BleRequest.CFG,
        "/json/nodes" to BleRequest.NODES,
        "/json/pins" to BleRequest.PINS,
        "/json/net" to BleRequest.NET,
        "/json/palx" to BleRequest.PALX,
    )

    private val BUNDLED = mapOf(
        "/" to "index.htm",
        "/index.htm" to "index.htm",
        "/style.css" to "style.css",
        "/common.js" to "common.js",
        "/iro.js" to "iro.js",
        "/omggif.js" to "omggif.js",
        "/favicon.ico" to "favicon.ico",
        "/settings" to "settings.htm",
        "/settings.htm" to "settings.htm",
        "/settings/wifi" to "settings_wifi.htm",
        "/settings/leds" to "settings_leds.htm",
        "/settings/dmx" to "settings_dmx.htm",
        "/settings/ui" to "settings_ui.htm",
        "/settings/sync" to "settings_sync.htm",
        "/settings/time" to "settings_time.htm",
        "/settings/sec" to "settings_sec.htm",
        "/settings/um" to "settings_um.htm",
        "/settings/2D" to "settings_2d.htm",
        "/settings/pin" to "settings_pin.htm",
        "/settings/pininfo" to "settings_pininfo.htm",
        "/edit" to "edit.htm",
        "/edit.htm" to "edit.htm",
        "/update" to "update.htm",
        "/update.htm" to "update.htm",
        "/welcome" to "welcome.htm",
        "/welcome.htm" to "welcome.htm",
        "/liveview" to "liveview.htm",
        "/liveview.htm" to "liveview.htm",
        "/liveview2D" to "liveviewws2D.htm",
        "/liveviewws2D.htm" to "liveviewws2D.htm",
        "/404.htm" to "404.htm",
        "/cpal.htm" to "cpal.htm",
        "/pixart.htm" to "pixart.htm",
        "/pxmagic.htm" to "pxmagic.htm",
        "/pixelforge.htm" to "pixelforge.htm",
        "/usermod.htm" to "usermod.htm",
    )
}

/** Inserts the BLE shim immediately after `<head>` so it runs before the page scripts. */
fun injectWledBleShim(html: String, shim: String): String {
    val tag = "<script>$shim</script>"
    val head = html.indexOf("<head>", ignoreCase = true)
    if (head < 0) return tag + html
    val at = head + "<head>".length
    return html.substring(0, at) + tag + html.substring(at)
}

fun jsStringLiteral(value: String): String = buildString {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '<' -> append("\\u003c")
            else -> append(ch)
        }
    }
    append('"')
}
