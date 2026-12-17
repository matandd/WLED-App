import Foundation
import Shared
import WebKit

/// Serves `wled-ble://` and bridges the page shim to the BLE link.
/// Wi-Fi pages stay on http and never enter this handler.
final class WledBleController: NSObject, WKURLSchemeHandler, WKScriptMessageHandler, WledPushListener {
    weak var webView: WKWebView?
    var device: Device? {
        didSet { syncPushes() }
    }

    private var pageClient: WledBlePageClient { AppDatabase.shared.wledBlePageClient }
    private var pushes: WledBlePushHub { AppDatabase.shared.wledBlePushHub }
    private var pushingMac: String?

    func webView(_ webView: WKWebView, start urlSchemeTask: WKURLSchemeTask) {
        guard let device else {
            finish(urlSchemeTask, status: 404, mime: "text/plain", body: Data("No device".utf8))
            return
        }
        let request = urlSchemeTask.request
        let path = Self.path(of: request.url)
        let method = request.httpMethod ?? "GET"
        let body = request.httpBody.flatMap { String(data: $0, encoding: .utf8) }
        let decision = WledWebRouter.shared.decide(method: method, rawPath: path)
        if decision.kind == "bundled" {
            serveBundled(decision, task: urlSchemeTask)
            return
        }
        if decision.kind == "wifi-only" {
            finish(urlSchemeTask, status: 403, mime: "text/plain", body: Data("Wi-Fi only".utf8))
            return
        }
        Task { [weak self] in
            guard let self else { return }
            do {
                let result = try await self.pageClient.execute(
                    device: device,
                    method: method,
                    path: path,
                    body: body
                )
                if Self.isSkin(path), result.status != 200 {
                    self.finish(urlSchemeTask, status: 200, mime: "text/css", body: Data())
                    return
                }
                let data = Data(result.body.utf8)
                self.finish(urlSchemeTask, status: Int(result.status), mime: result.mimeType, body: data)
            } catch {
                if Self.isSkin(path) {
                    self.finish(urlSchemeTask, status: 200, mime: "text/css", body: Data())
                    return
                }
                self.finish(urlSchemeTask, status: 502, mime: "text/plain", body: Data(error.localizedDescription.utf8))
            }
        }
    }

    func webView(_ webView: WKWebView, stop urlSchemeTask: WKURLSchemeTask) {}

    func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        guard let device, let fields = message.body as? [String: Any] else { return }
        let id = (fields["id"] as? NSNumber)?.intValue ?? (fields["id"] as? Int) ?? 0
        let method = fields["method"] as? String ?? "GET"
        let url = fields["url"] as? String ?? "/"
        let payload = fields["body"] as? String ?? ""
        let path = Self.path(of: URL(string: url))
        Task { [weak self] in
            guard let self else { return }
            let result: WledHttpResult
            do {
                if method.uppercased() == "WS" {
                    result = try await self.pageClient.websocketSend(device: device, text: payload)
                } else {
                    result = try await self.pageClient.execute(
                        device: device,
                        method: method,
                        path: path,
                        body: payload
                    )
                }
            } catch {
                result = WledHttpResult(status: 502, mimeType: "text/plain", body: error.localizedDescription)
            }
            let js = "window.__wledBleDone(\(id),\(result.status),\(WledWebRouterKt.jsStringLiteral(value: result.mimeType)),\(WledWebRouterKt.jsStringLiteral(value: result.body)))"
            await MainActor.run { [weak self] in
                self?.webView?.evaluateJavaScript(js, completionHandler: nil)
            }
        }
    }

    // Called from a Kotlin coroutine off the main actor. The class is MainActor-isolated.
    nonisolated func onPush(json: String) {
        let js = "window.__wledBlePush(\(WledWebRouterKt.jsStringLiteral(value: json)))"
        DispatchQueue.main.async { [weak self] in
            self?.webView?.evaluateJavaScript(js, completionHandler: nil)
        }
    }

    static func shimSource() -> String {
        let named = Bundle.main.url(forResource: "shim", withExtension: "js", subdirectory: "wled-ui")
        let flat = Bundle.main.url(forResource: "shim", withExtension: "js")
        guard let url = named ?? flat, let text = try? String(contentsOf: url, encoding: .utf8) else {
            return ""
        }
        return text
    }

    private func syncPushes() {
        guard let device else {
            pushes.stop()
            pushingMac = nil
            return
        }
        if pushingMac == device.macAddress { return }
        pushingMac = device.macAddress
        pushes.start(device: device, listener: self)
    }

    private func serveBundled(_ decision: WledRouteDecision, task: WKURLSchemeTask) {
        guard let name = decision.fileName, let data = Self.loadUi(name) else {
            finish(task, status: 404, mime: "text/plain", body: Data("Missing UI file".utf8))
            return
        }
        finish(task, status: 200, mime: decision.mimeType, body: data)
    }

    private static func loadUi(_ name: String) -> Data? {
        let nested = Bundle.main.url(forResource: name, withExtension: nil, subdirectory: "wled-ui/16.0.1")
        let flat = Bundle.main.url(forResource: name, withExtension: nil)
        guard let url = nested ?? flat else { return nil }
        return try? Data(contentsOf: url)
    }

    private static func isSkin(_ path: String) -> Bool {
        let bare = path.split(separator: "?", maxSplits: 1).first.map(String.init) ?? path
        return bare == "/skin.css" || bare.hasSuffix("/skin.css")
    }

    private static func path(of url: URL?) -> String {
        guard let url else { return "/" }
        let path = url.path.isEmpty ? "/" : url.path
        if let query = url.query, !query.isEmpty { return path + "?" + query }
        return path
    }

    private func finish(_ task: WKURLSchemeTask, status: Int, mime: String, body: Data) {
        guard let url = task.request.url ?? URL(string: "wled-ble://device/") else { return }
        guard let response = HTTPURLResponse(
            url: url,
            statusCode: status,
            httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": mime, "Cache-Control": "no-store"]
        ) else { return }
        task.didReceive(response)
        task.didReceive(body)
        task.didFinish()
    }
}
