import Foundation

// A watch app's settings, declared in its store page (store.md, the store record's description) under a "Settings"
// heading, one bullet per value the app reads from its store on the phone:
//
//   - **Label** (`key`, kind, limits): what to put there.
//
// kind: "https address", "list" (one item per row, stored one per line), else plain text. Limits: "up to N
// characters" (for a list, each item), "list of up to N" (items). The app's page shows a field per declared key,
// from install, with the label, the hint and the check below; an app that declares nothing gets the keys it read.

public struct SettingSpec: Equatable, Sendable {
    public enum Kind: Equatable, Sendable {
        case text, httpsAddress
        case list(maxItems: Int?)
    }

    public let key: String, label: String, hint: String
    public let kind: Kind
    /// UTF-8 bytes; for a list, per item.
    public let maxLength: Int?

    public init(key: String, label: String, hint: String, kind: Kind, maxLength: Int? = nil) {
        (self.key, self.label, self.hint, self.kind, self.maxLength) = (key, label, hint, kind, maxLength)
    }

    public var isList: Bool { if case .list = kind { true } else { false } }

    /// The declared settings in a store page; none without a "Settings" heading.
    public static func parse(_ markdown: String) -> [SettingSpec] {
        // a bullet wrapped onto indented lines is one line
        var lines: [String] = []
        for raw in markdown.components(separatedBy: "\n") {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if raw.first?.isWhitespace == true, !line.isEmpty, !line.hasPrefix("-"), !line.hasPrefix("*"),
               let last = lines.last, last.hasPrefix("-") || last.hasPrefix("*") {
                lines[lines.count - 1] = last + " " + line
            } else {
                lines.append(line)
            }
        }
        var out: [SettingSpec] = [], inSettings = false
        for line in lines {
            if line.hasPrefix("#") {
                inSettings = line.drop { $0 == "#" }.trimmingCharacters(in: .whitespaces).lowercased() == "settings"
                continue
            }
            guard inSettings, let m = line.firstMatch(of: bullet) else { continue }
            guard let key = try? storageKey(Data(m.2.utf8)), !out.contains(where: { $0.key == key }) else { continue }
            let terms = String(m.3 ?? "").lowercased()
            let kind: Kind
            if terms.contains("https address") {
                kind = .httpsAddress
            } else if terms.contains("list") {
                kind = .list(maxItems: terms.firstMatch(of: #/list of up to (\d+)/#).flatMap { Int($0.1) })
            } else {
                kind = .text
            }
            let max = terms.firstMatch(of: #/up to (\d+) characters/#).flatMap { Int($0.1) }
            out.append(SettingSpec(key: key, label: String(m.1), hint: String(m.4).trimmingCharacters(in: .whitespaces),
                                   kind: kind, maxLength: max))
        }
        return out
    }

    /// What to store for `text` (a list: one item per line), or why not. Empty is `.success(nil)`: delete the value.
    public func check(_ text: String) -> Result<Data?, SettingProblem> {
        if isList { return check(items: text.components(separatedBy: "\n")) }
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.isEmpty { return .success(nil) }
        if looksSecret(t) { return .failure(.token) }
        if t.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) { return .failure(.lineBreak) }
        if kind == .httpsAddress {
            let lower = t.lowercased()
            if lower.hasPrefix("http://") { return .failure(.http) }
            guard lower.hasPrefix("https://"), let url = URL(string: t), let h = url.host, !h.isEmpty,
                  !t.contains(" ") else { return .failure(.notAddress) }
        }
        let max = maxLength ?? SettingLink.valueMax
        if t.utf8.count > max { return .failure(.tooLong(max)) }
        return .success(Data(t.utf8))
    }

    /// A list's rows, blank ones dropped; empty is `.success(nil)`.
    public func check(items: [String]) -> Result<Data?, SettingProblem> {
        let rows = items.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        if rows.isEmpty { return .success(nil) }
        if case .list(let n?) = kind, rows.count > n { return .failure(.tooMany(n)) }
        for r in rows {
            if looksSecret(r) { return .failure(.token) }
            if r.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) { return .failure(.lineBreak) }
            if let max = maxLength, r.utf8.count > max { return .failure(.itemTooLong(max)) }
        }
        let joined = rows.joined(separator: "\n")
        guard joined.utf8.count <= SettingLink.valueMax else { return .failure(.tooLong(SettingLink.valueMax)) }
        return .success(Data(joined.utf8))
    }

    /// For an https address: its host, the one the app's `http:<host>` permission and headers are for.
    public func host(_ value: Data?) -> String? {
        guard kind == .httpsAddress, let v = value, let s = String(data: v, encoding: .utf8),
              let h = URL(string: s)?.host?.lowercased(), !h.isEmpty else { return nil }
        return h
    }
}

// "- **Label** (`key`, terms): hint", the hint optional
nonisolated(unsafe) private let bullet = #/^[-*]\s+\*\*(.+?)\*\*\s*\(`([^`]+)`(?:,\s*([^)]*))?\)\s*:?\s*(.*)$/#

public enum SettingProblem: Error, Equatable, Sendable {
    case token, lineBreak, tooLong(Int), http, notAddress, tooMany(Int), itemTooLong(Int)

    /// What the user reads under the field.
    public var message: String {
        switch self {
        case .token: "That looks like a token, so it wasn't saved. A token goes in Headers, which stay on this phone."
        case .lineBreak: "Not saved: it has a line break."
        case .tooLong(let n): "Not saved: the watch takes up to \(n) characters."
        case .http: "Not saved: the phone only reaches https:// addresses. Use the https:// address of the same place."
        case .notAddress: "Not saved: enter a full address that starts with https://."
        case .tooMany(let n): "Not saved: the watch shows up to \(n) items."
        case .itemTooLong(let n): "Not saved: each item can be up to \(n) characters."
        }
    }
}

/// Settings declared for apps whose store page doesn't carry them yet; the store page wins once it does.
/// ponytail: copies of those store.md sections; drop an entry when its store page has one.
public let builtInSettings: [String: String] = [
    "ha-remote": """
        ## Settings
        - **Home Assistant address** (`ha.url`, https address, up to 200 characters): the address you open Home Assistant at, starting with https://.
        """,
    "fall-alert": """
        ## Settings
        - **Alert address** (`alert.url`, https address, up to 255 characters): the web address that alerts your contact, starting with https://.
        """,
    "before-i-go": """
        ## Settings
        - **Things to check** (`items`, list of up to 6, up to 28 characters): one per row. Leave it empty for Keys, Wallet, Phone, Charger.
        """,
    "did-i-already": """
        ## Settings
        - **Things to track** (`items`, list of up to 10, up to 28 characters): one per row. Leave it empty for the built-in four.
        """,
]

extension SettingLink {
    /// Why this link can't set a value for an app that declares `specs`, or nil. An app that declares none takes any
    /// key; one that does, only its declared keys, checked as its watch app takes them.
    public func refusal(_ specs: [SettingSpec]) -> String? {
        if specs.isEmpty { return nil }
        guard let spec = specs.first(where: { $0.key == key }) else { return Problem.key.message }
        if case .failure(let p) = spec.check(String(decoding: value, as: UTF8.self)) { return p.message }
        return nil
    }
}

/// An app's declared settings: from its store page, else the built-in copy.
public func declaredSettings(package: String, description: String?) -> [SettingSpec] {
    let fromStore = description.map(SettingSpec.parse) ?? []
    return fromStore.isEmpty ? SettingSpec.parse(builtInSettings[package.lowercased()] ?? "") : fromStore
}
