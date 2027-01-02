import Foundation

// Saved requests (docs/miniapp-rpc.md, `http.saved`): web requests an app's settings page writes down on the phone.
// The watch names one and gives its values; it never sees the address, the ids or the keys in it, and with only
// `saved:<host>` allowed it can't send anything else there.

public let savedMax = 64, savedBytesMax = 64 << 10

/// The longest reply `keep` cuts: a saved request's, and a settings page's.
public let keepDownloadMax = 1 << 20, keepPageDownloadMax = 4 << 20

/// The user's answer for a cap, nil when there is none. A saved request runs with its own or with `http:` (any request
/// to that host); a host allowed or denied for saved requests only isn't asked about for more.
public func capGrant(_ grants: [String: Bool], _ cap: String) -> Bool? {
    if let answer = grants[cap] { return answer }
    if cap.hasPrefix("saved:") { return grants["http:" + cap.dropFirst(6)] }
    if cap.hasPrefix("http:"), grants["saved:" + cap.dropFirst(5)] != nil { return false }
    return nil
}

/// One request as the page wrote it.
public struct SavedRequest: Codable, Equatable, Sendable {
    /// A value the watch gives: a `number` from `min` to `max`, or a `text` of at most `max` bytes.
    public struct Param: Codable, Equatable, Sendable {
        var type: String, min: Double?, max: Double

        var valid: Bool { type == "number" ? min.map { $0 <= max } ?? false : type == "text" && (1...100).contains(max) }

        func takes(_ v: String) -> Bool {
            if type == "text" { return (1...Int(max)).contains(v.utf8.count) }
            // JSON's own, at most 9 digits and 3 decimals
            guard v.range(of: #"^-?(0|[1-9][0-9]{0,8})(\.[0-9]{1,3})?\z"#, options: .regularExpression) != nil,
                  let d = Double(v), let min else { return false }
            return (min...max).contains(d)
        }
    }

    var method: String, url: String, body: String?, keep: [String]?, params: [Param]?

    /// The address up to its path.
    private var origin: Substring { url.dropFirst(8).firstIndex { $0 == "/" || $0 == "?" }.map { url[..<$0] } ?? url[...] }
    private var json: Bool { body?.first { !$0.isWhitespace }.map { $0 == "{" || $0 == "[" } ?? false }

    /// nil: a request the phone wouldn't keep.
    public var host: String? {
        // `$1` only after the host, so no value of the watch's can change where the request goes
        guard url.utf8.count <= 2048, url.hasPrefix("https://"), !origin.contains(where: { "$@\\".contains($0) }),
              url.utf8.allSatisfy({ (0x21...0x7E).contains($0) && !"\"#<>\\^`{|}".utf8.contains($0) }),
              let host = httpsURL(Data(origin.utf8))?.host.flatMap(headerHost),
              HTTPCall.methods.contains(method), method != "GET" || (body ?? "").isEmpty, (body ?? "").utf8.count <= 4096,
              (params ?? []).count <= 9, (params ?? []).allSatisfy(\.valid), keep.map(keepValid) ?? true else { return nil }
        // a text outside a JSON string would be JSON of the watch's: with "x" for each it isn't JSON any more
        let probe = (params ?? []).map { $0.type == "number" ? "0" : "x" }
        guard fill(url, json: false, probe) != nil, let filled = fill(body ?? "", json: json, probe),
              !json || jsonWords(filled) else { return nil }
        return host
    }

    /// The request with the watch's values in place of `$1`…`$9`; BAD_REQUEST for a value it doesn't take.
    func call(_ values: [Data]) throws -> HTTPCall {
        let params = params ?? [], v = values.compactMap { String(data: $0, encoding: .utf8) }
        guard let host, v.count == values.count, v.count == params.count, zip(params, v).allSatisfy({ $0.takes($1) }),
              let u = fill(url, json: false, v), let b = fill(body ?? "", json: json, v),
              // "." and ".." go up in the path: another address than the page's
              !u.prefix(while: { $0 != "?" }).split(separator: "/").contains(where: {
                  [".", ".."].contains($0.replacingOccurrences(of: "%2e", with: ".", options: .caseInsensitive)) }),
              let url = httpsURL(Data(u.utf8)), url.host.flatMap(headerHost) == host else { throw RPCStatus.badRequest }
        return HTTPCall(method: method, url: url, body: Data(b.utf8))
    }

    /// `$1`…`$9` replaced in one pass, nil for one without a param. In JSON a number takes the quotes around it along
    /// and a text is escaped; elsewhere a text is percent-encoded.
    private func fill(_ text: String, json: Bool, _ v: [String]) -> String? {
        let t = Array(text.utf8), quote = UInt8(ascii: "\"")
        var out: [UInt8] = [], i = 0
        while i < t.count {
            guard t[i] == UInt8(ascii: "$"), i + 1 < t.count, (0x31...0x39).contains(t[i + 1]) else { out.append(t[i]); i += 1; continue }
            let n = Int(t[i + 1] - 0x31)
            guard let p = params, n < p.count else { return nil }
            let quoted = json && i > 0 && t[i - 1] == quote && !(i > 1 && t[i - 2] == UInt8(ascii: "\\")) && i + 2 < t.count && t[i + 2] == quote
            i += 2
            if p[n].type == "number" {
                if quoted { out.removeLast(); i += 1 }
                out += v[n].utf8
            } else if json {
                out += jsonText(v[n]).utf8.dropFirst().dropLast()
            } else {
                out += (v[n].addingPercentEncoding(withAllowedCharacters: unreserved) ?? "").utf8
            }
        }
        return String(decoding: out, as: UTF8.self)
    }
}

private let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")

private func decode(_ stored: String?) -> [String: SavedRequest] {
    stored.flatMap { try? JSONDecoder().decode([String: SavedRequest].self, from: Data($0.utf8)) } ?? [:]
}

/// What the page saves, `{name: request, or null to delete it}`; BAD_REQUEST if any of it is wrong.
private func savedPatch(_ patch: String) throws -> [String: SavedRequest?] {
    guard let p = try? JSONDecoder().decode([String: SavedRequest?].self, from: Data(patch.utf8)),
          p.allSatisfy({ (try? storageKey(Data($0.key.utf8))) != nil && ($0.value == nil || $0.value?.host != nil) })
    else { throw RPCStatus.badRequest }
    return p
}

/// The hosts a page's patch sends to.
public func savedHosts(_ patch: String) throws -> [String] { Set(try savedPatch(patch).values.compactMap { $0?.host }).sorted() }

/// The names in the store.
public func savedNames(_ stored: String?) -> [String] { decode(stored).keys.sorted() }

/// The store with the page's patch in it, nil when it's empty: all of it or, with an error, nothing.
public func savedMerge(_ stored: String?, _ patch: String) throws -> String? {
    var all = decode(stored)
    for (k, r) in try savedPatch(patch) { all[k] = r }
    if all.isEmpty { return nil }
    let e = JSONEncoder()
    e.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    let d = try e.encode(all)
    guard all.count <= savedMax, d.count <= savedBytesMax else { throw RPCStatus.tooLarge }
    return String(decoding: d, as: UTF8.self)
}

/// `name_len:u8 ‖ name ‖ (len:u8 ‖ value)*` against the store: the request, and the fields its reply is cut to.
/// NOT_FOUND: no request of that name.
public func savedCall(_ stored: String?, _ args: Data) throws -> (call: HTTPCall, keep: [String]?) {
    let a = [UInt8](args)
    var parts: [Data] = [], i = 0
    while i < a.count {
        let end = i + 1 + Int(a[i])
        guard end <= a.count else { throw RPCStatus.badRequest }
        parts.append(Data(a[(i + 1)..<end]))
        i = end
    }
    guard let first = parts.first else { throw RPCStatus.badRequest }
    guard let r = decode(stored)[try storageKey(first)] else { throw RPCStatus.notFound }
    return (try r.call(Array(parts.dropFirst())), r.keep)
}

/// The fields a reply is cut to: at most 16, a dot goes into an object.
public func keepValid(_ fields: [String]) -> Bool {
    fields.count <= 16 && fields.allSatisfy {
        $0.utf8.count <= 64 && $0.range(of: #"^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+)*\z"#, options: .regularExpression) != nil }
}

private func jsonText(_ v: Any) -> String {
    (try? JSONSerialization.data(withJSONObject: v, options: [.fragmentsAllowed, .withoutEscapingSlashes]))
        .map { String(decoding: $0, as: UTF8.self) } ?? "null"
}

/// A JSON reply cut to `fields` (a dotted name goes into objects): an object becomes a flat object of the fields it
/// has, in `fields` order, `{"state":"on","attributes.brightness":128}`; an array, an array of those for its objects.
/// Nothing for [] or a reply that isn't JSON.
public func keepFields(_ body: Data, _ fields: [String]) -> Data {
    guard !fields.isEmpty, let any = try? JSONSerialization.jsonObject(with: body, options: [.fragmentsAllowed])
    else { return Data() }
    func lookup(_ o: [String: Any], _ path: String) -> Any? {
        var at: Any? = o
        for part in path.split(separator: ".") { at = (at as? [String: Any])?[String(part)] }
        return at
    }
    func one(_ o: [String: Any]) -> String {
        "{" + fields.compactMap { f in lookup(o, f).map { jsonText(f) + ":" + jsonText($0) } }.joined(separator: ",") + "}"
    }
    if let o = any as? [String: Any] { return Data(one(o).utf8) }
    if let a = any as? [Any] { return Data(("[" + a.compactMap { ($0 as? [String: Any]).map(one) }.joined(separator: ",") + "]").utf8) }
    return Data()
}

/// Whether everything outside the strings of `s` is JSON's own: brackets, numbers, true, false, null.
private func jsonWords(_ s: String) -> Bool {
    let d = Array(s.utf8), quote = UInt8(ascii: "\""), marks = Set("{}[],: \t\r\n".utf8)
    var i = 0
    while i < d.count {
        let start = i
        if d[i] == quote {
            i += 1
            while i < d.count, d[i] != quote { i += d[i] == UInt8(ascii: "\\") ? 2 : 1 }
            guard i < d.count else { return false }
            i += 1
        } else if marks.contains(d[i]) {
            i += 1
        } else {
            while i < d.count, d[i] != quote, !marks.contains(d[i]) { i += 1 }
            guard String(decoding: d[start..<i], as: UTF8.self)
                .range(of: #"^(-?[0-9]+(\.[0-9]+)?([eE][+-]?[0-9]+)?|true|false|null)\z"#, options: .regularExpression) != nil
            else { return false }
        }
    }
    return true
}
