import Foundation

// storage (docs/miniapp-rpc.md, 0x60–0x62): a watch app's key/value store on the phone, past the watch's 4 KiB.
// One file per key under <root>/<package as hex>/; the app gives a root kept out of backups.

/// A key: 1–16 bytes of `A–Z a–z 0–9 . _ -` (safe as a file name); BAD_REQUEST otherwise.
public func storageKey(_ d: Data) throws -> String {
    let ok = (1...16).contains(d.count) && d.allSatisfy { b in
        (0x30...0x39).contains(b) || (0x41...0x5A).contains(b) || (0x61...0x7A).contains(b) || [0x2E, 0x5F, 0x2D].contains(b)
    }
    guard ok, let s = String(data: d, encoding: .ascii) else { throw RPCStatus.badRequest }
    return s
}

/// `length:u16`, then the value in 121-byte chunks.
public func valueRecords(_ value: Data) -> [Data] {
    var head = Data()
    head.le(UInt16(clamping: value.count))
    return [head] + stride(from: 0, to: value.count, by: 121).map {
        Data(value[value.startIndex + $0..<value.startIndex + min($0 + 121, value.count)])
    }
}

public final class KeyValueStore: @unchecked Sendable {
    /// Keys and values together, per package.
    public static let quota = 64 * 1024
    let root: URL

    public init(root: URL) { self.root = root }

    func dir(_ package: String) -> URL {
        root.appendingPathComponent(Data(package.utf8).map { String(format: "%02x", $0) }.joined(), isDirectory: true)
    }

    public func get(_ package: String, _ key: String) -> Data? {
        try? Data(contentsOf: dir(package).appendingPathComponent(key))
    }

    /// TOO_LARGE when the package would go over its quota.
    public func put(_ package: String, _ key: String, _ value: Data) throws {
        let others = used(package) - (get(package, key).map { $0.count + key.utf8.count } ?? 0)
        guard others + key.utf8.count + value.count <= Self.quota else { throw RPCStatus.tooLarge }
        try FileManager.default.createDirectory(at: dir(package), withIntermediateDirectories: true)
        try value.write(to: dir(package).appendingPathComponent(key), options: .atomic)
    }

    public func delete(_ package: String, _ key: String) {
        try? FileManager.default.removeItem(at: dir(package).appendingPathComponent(key))
    }

    /// Delete from the Watch.
    public func clear(_ package: String) {
        try? FileManager.default.removeItem(at: dir(package))
        try? FileManager.default.removeItem(at: seenFile(package))
    }

    // Settings: the keys an app reads with `storage.get` and never writes itself are what the user gives it (a
    // server's address, a card). The app's page shows them as fields, with when the app last read each and when the
    // user last saved it. Kept next to the package's folder, not in it, so they don't count against its quota.
    struct Seen: Codable {
        var read: Set<String> = [], written: Set<String> = []
        var readAt: [String: Date]? = nil, savedAt: [String: Date]? = nil
    }

    func seenFile(_ package: String) -> URL { dir(package).appendingPathExtension("keys") }

    func seen(_ package: String) -> Seen {
        (try? Data(contentsOf: seenFile(package))).flatMap { try? JSONDecoder().decode(Seen.self, from: $0) } ?? Seen()
    }

    func remember(_ package: String, _ change: (inout Seen) -> Void) {
        var s = seen(package)
        let before = s
        change(&s)
        guard s.read != before.read || s.written != before.written || s.readAt != before.readAt
                || s.savedAt != before.savedAt else { return }
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        try? JSONEncoder().encode(s).write(to: seenFile(package), options: .atomic)
    }

    /// The app asked for `key` (`storage.get`).
    public func noteRead(_ package: String, _ key: String, at: Date = .now) {
        remember(package) { $0.read.insert(key); $0.readAt = ($0.readAt ?? [:]).merging([key: at]) { _, n in n } }
    }

    /// The user saved or cleared `key` on the phone (the app's page, a link).
    public func noteSaved(_ package: String, _ key: String, at: Date = .now) {
        remember(package) { $0.savedAt = ($0.savedAt ?? [:]).merging([key: at]) { _, n in n } }
    }

    /// Whether the app has read `key` since the user last saved it; nil before either.
    public func watchHas(_ package: String, _ key: String) -> Bool? {
        let s = seen(package)
        guard let saved = s.savedAt?[key] else { return nil }
        return (s.readAt?[key]).map { $0 >= saved } ?? false
    }
    /// The app wrote `key` itself (`storage.put`): its own data, not a setting.
    public func noteWritten(_ package: String, _ key: String) { remember(package) { $0.written.insert(key) } }

    /// For an app that declares no settings: the keys it reads or the user gave it (a link), minus those it writes.
    public func settings(_ package: String) -> [String] {
        let s = seen(package)
        let stored = (try? FileManager.default.contentsOfDirectory(atPath: dir(package).path)) ?? []
        return s.read.union(stored.filter { (try? storageKey(Data($0.utf8))) != nil }).subtracting(s.written).sorted()
    }

    /// Bytes of keys and values the package holds.
    public func used(_ package: String) -> Int {
        let files = (try? FileManager.default.contentsOfDirectory(at: dir(package), includingPropertiesForKeys: [.fileSizeKey])) ?? []
        return files.reduce(0) { $0 + $1.lastPathComponent.utf8.count + ((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
    }
}

/// `fmc://set?app=<package>&key=<key>&value=<text>`: a setting for one watch app, put into its store (the same one
/// `storage.get` reads), so a watch app learns what can't be typed on the watch: a server's address, say. The user
/// confirms each one in the app, and the app shows the value first: any web page or QR code can make such a link.
public struct SettingLink: Equatable, Sendable {
    public static let valueMax = 512
    public let package, key: String
    public let value: Data

    /// nil for any other link, an odd package name, a bad key, or a value `settingValue` refuses.
    public static func parse(_ url: URL) -> SettingLink? { try? check(url).get() }

    /// Whether `url` is a setting link at all (`fmc://set`), whatever is wrong with it.
    public static func isSettingLink(_ url: URL) -> Bool {
        url.scheme?.lowercased() == "fmc" && URLComponents(url: url, resolvingAgainstBaseURL: false)?.host == "set"
    }

    public enum Problem: Error, Equatable, Sendable {
        case notALink, app, key, value, token

        public var message: String {
            switch self {
            case .notALink: "This isn't a setting link."
            case .app: "The link doesn't name a watch app this phone can set."
            case .key: "The link doesn't name a setting the app can read."
            case .value: "The link's value is missing, longer than 512 characters, or has characters a setting can't hold."
            case .token: "The link carries a token. A token goes in the app's Headers, which stay on this phone, not in a link."
            }
        }
    }

    /// The link, or why it can't be saved. A value may hold line breaks: a list, one item per line.
    public static func check(_ url: URL) -> Result<SettingLink, Problem> {
        guard isSettingLink(url), let c = URLComponents(url: url, resolvingAgainstBaseURL: false),
              c.path.isEmpty || c.path == "/" else { return .failure(.notALink) }
        func one(_ name: String) -> String? {
            let v = (c.queryItems ?? []).filter { $0.name == name }
            return v.count == 1 ? v[0].value : nil
        }
        guard let package = one("app"), (1...32).contains(package.utf8.count),
              package.utf8.allSatisfy({ b in (0x61...0x7A).contains(b) || (0x30...0x39).contains(b) || [0x2D, 0x5F, 0x2E].contains(b) })
        else { return .failure(.app) }
        guard let k = one("key"), let key = try? storageKey(Data(k.utf8)) else { return .failure(.key) }
        guard let v = one("value") else { return .failure(.value) }
        if looksSecret(v) { return .failure(.token) }
        guard let value = settingValue(v, lines: true) else { return .failure(.value) }
        return .success(SettingLink(package: package, key: key, value: value))
    }

    /// A link whose value looks like a token: refused, and the app says where a token goes instead.
    public static func isSecret(_ url: URL) -> Bool {
        guard let c = URLComponents(url: url, resolvingAgainstBaseURL: false), c.scheme?.lowercased() == "fmc",
              c.host == "set" else { return false }
        return (c.queryItems ?? []).contains { $0.name == "value" && looksSecret($0.value ?? "") }
    }
}

/// A value that is a token rather than a setting: `Bearer …`, or a JSON Web Token (three base64url parts, the first
/// starting `eyJ`, as Home Assistant's long-lived tokens do). A token belongs in an app's headers, in the Keychain:
/// a setting goes to the watch, over Bluetooth anyone nearby can read.
public func looksSecret(_ value: String) -> Bool {
    let v = value.trimmingCharacters(in: .whitespacesAndNewlines)
    if v.lowercased().hasPrefix("bearer ") { return true }
    let parts = v.split(separator: ".", omittingEmptySubsequences: false)
    let b64url = { (p: Substring) in !p.isEmpty && p.unicodeScalars.allSatisfy {
        CharacterSet.alphanumerics.contains($0) && $0.isASCII || $0 == "-" || $0 == "_" } }
    return parts.count == 3 && parts[0].hasPrefix("eyJ") && parts.allSatisfy(b64url)
}

/// What a setting field or link may hold: 1–`SettingLink.valueMax` bytes of UTF-8, no control characters (`lines`:
/// but line breaks, a list's), no token.
public func settingValue(_ text: String, lines: Bool = false) -> Data? {
    guard (1...SettingLink.valueMax).contains(text.utf8.count),
          !text.unicodeScalars.contains(where: { $0.properties.generalCategory == .control && !(lines && $0 == "\n") }),
          !looksSecret(text)
    else { return nil }
    return Data(text.utf8)
}
