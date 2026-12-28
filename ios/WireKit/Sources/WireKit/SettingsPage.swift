import Foundation

// An app's settings page (docs/apps.md, "Settings pages"): one HTML file next to the app in fmctools/apps, shown in a
// web view while the user looks at it. It has no network and can't leave its document; `fmc` below is all it reaches.

/// Where the page of a store app is. Reviewed and merged with the app, so only that repo's pages ever run.
/// ponytail: straight from GitHub; a file field on the store's record if GitHub ever is a problem
public func settingsPageURL(_ slug: String, figos: Bool = false) -> URL {
    URL(string: "https://raw.githubusercontent.com/fmctools/apps/main")!.appending(path: figos ? "figos" : "apps").appending(path: slug).appending(path: "settings.html")
}

/// The page behind our policy and bridge. They come first: no script of the page runs before them, and a policy the
/// page adds itself can only narrow this one.
public func settingsDocument(_ html: String) -> String {
    """
    <!doctype html><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; form-action 'none'; base-uri 'none'">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <style>:root { color-scheme: light dark; font: 17px system-ui }</style>
    <script>{
      const call = (...a) => webkit.messageHandlers.fmc.postMessage(a.map(String));
      window.fmc = Object.freeze({
        get: k => call("get", k), set: (k, v) => call("set", k, v ?? ""),
        headers: h => call("headers", h), setHeader: (h, n, v) => call("setHeader", h, n, v ?? ""),
        request: (m, u, b) => call("request", m, u, b ?? ""), phoneOnly: true,
        login: (h, o) => call("login", h, o.authorize, o.token, o.client, o.scope ?? ""), logout: h => call("logout", h),
        haptic: kind => call("haptic", kind),
      });
    }</script>
    \(html)
    """
}

/// A host as `http:<host>` caps have it: lowercase, no scheme, port or path; a name (`_` allowed, as in some local
/// names) or an IPv6 address, with or without its brackets. nil for anything else.
public func headerHost(_ text: String) -> String? {
    var h = text.lowercased()
    if h.hasPrefix("["), h.hasSuffix("]"), h.contains(":") { h = String(h.dropFirst().dropLast()) }
    let colons = h.utf8.filter { $0 == 0x3A }.count
    if colons > 0 { // IPv6: two or more colons, hex digits and the dots of an IPv4 tail; one colon would be a port
        return colons >= 2 && h.utf8.count <= 45 && h.utf8.allSatisfy {
            (0x30...0x39).contains($0) || (0x61...0x66).contains($0) || $0 == 0x3A || $0 == 0x2E } ? h : nil
    }
    return (1...253).contains(h.utf8.count) && h.utf8.allSatisfy {
        (0x61...0x7A).contains($0) || (0x30...0x39).contains($0) || [0x2D, 0x2E, 0x5F].contains($0) } ? h : nil
}

/// The longest reply a settings page gets, after a `#keep=` cut.
public let settingsReplyMax = 256 << 10

/// `fmc.request`: a method http.request has, an https address, no body on a GET, and the fields a `#keep=` at the
/// end of the address cuts the reply to (`keepFields`). nil: refused.
public func settingsCall(_ method: String, _ url: String, _ body: String) -> (call: HTTPCall, keep: [String]?)? {
    guard HTTPCall.methods.contains(method), let (address, keep) = try? splitKeep(url),
          let u = httpsURL(Data(address.utf8)), method != "GET" || body.isEmpty else { return nil }
    return (HTTPCall(method: method, url: u, body: Data(body.utf8)), keep)
}

/// A header a page may set: a plain name, and a value of printable ASCII ("" removes the header). nil: refused.
public func settingsHeader(_ name: String, _ value: String) -> HTTPHeader? {
    guard (1...64).contains(name.utf8.count), name.utf8.allSatisfy({
        (0x61...0x7A).contains($0) || (0x41...0x5A).contains($0) || (0x30...0x39).contains($0) || $0 == 0x2D || $0 == 0x5F }),
          value.utf8.count <= 4096, value.utf8.allSatisfy({ (0x20...0x7E).contains($0) }) else { return nil }
    return HTTPHeader(name: name, value: value)
}
