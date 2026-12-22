import SwiftUI
import WebKit
import WireKit

/// A watch app's own settings page (docs/apps.md, "Settings pages").
struct SettingsPage: UIViewRepresentable {
    let package: String, html: String

    func makeCoordinator() -> SettingsBridge { SettingsBridge(package: package) }

    func makeUIView(context: Context) -> WKWebView { context.coordinator.webView(html) }

    func updateUIView(_ view: WKWebView, context: Context) {}
}

/// What the page can do: read and write its own app's settings, and set (never read) that app's headers.
/// Refusals reach the page as an Error whose message is `invalid`, `token` or `full`.
@MainActor final class SettingsBridge: NSObject, WKScriptMessageHandlerWithReply, WKNavigationDelegate {
    let package: String
    init(package: String) { self.package = package }

    func webView(_ html: String) -> WKWebView {
        let c = WKWebViewConfiguration()
        c.websiteDataStore = .nonPersistent()
        c.userContentController.addScriptMessageHandler(self, contentWorld: .page, name: "fmc")
        let v = WKWebView(frame: .zero, configuration: c)
        v.navigationDelegate = self
        v.isOpaque = false
        v.backgroundColor = .systemGroupedBackground
        #if DEBUG
        v.isInspectable = true
        #endif
        v.loadHTMLString(settingsDocument(html), baseURL: nil)
        return v
    }

    /// Only the document itself: a link or `location = …` could carry the settings out.
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
        action.request.url?.absoluteString == "about:blank" ? .allow : .cancel
    }

    func userContentController(_ c: WKUserContentController, didReceive message: WKScriptMessage) async -> (Any?, String?) {
        guard message.frameInfo.isMainFrame, let a = message.body as? [String] else { return (nil, "invalid") }
        return call(a)
    }

    private func call(_ a: [String]) -> (Any?, String?) {
        let store = PhoneServices.storage
        switch (a.first, a.count) {
        case ("get", 2):
            guard let key = try? storageKey(Data(a[1].utf8)) else { return (nil, "invalid") }
            return (store.get(package, key).flatMap { String(data: $0, encoding: .utf8) } ?? NSNull(), nil)
        case ("set", 3):
            guard let key = try? storageKey(Data(a[1].utf8)) else { return (nil, "invalid") }
            if a[2].isEmpty { store.delete(package, key); return (NSNull(), nil) }
            if looksSecret(a[2]) { return (nil, "token") }
            guard let value = settingValue(a[2], lines: true) else { return (nil, "invalid") }
            do { try store.put(package, key, value) } catch { return (nil, "full") }
            return (NSNull(), nil)
        case ("headers", 2):
            guard let host = headerHost(a[1]) else { return (nil, "invalid") }
            return (Permissions.shared.headers(package, host).map(\.name), nil)
        case ("setHeader", 4):
            guard let host = headerHost(a[1]), let h = settingsHeader(a[2], a[3]) else { return (nil, "invalid") }
            Permissions.shared.setHeader(package, host, h)
            return (NSNull(), nil)
        default: return (nil, "invalid")
        }
    }
}
