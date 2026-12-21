import Foundation

// Wallet (the watch app `wallet`, apps/wallet in fmctools/apps) reads its cards from the app's store: keys `card1` to
// `card8`, each value `type|title|code`. The checks below are the watch's own (its card.rs and main.rs), so a card that
// saves here draws there, and a value the watch can't read is named here with the same reason.

public enum WalletCards {
    public static let package = "wallet"
    public static let count = 8
    /// Bytes of title the watch keeps.
    public static let titleMax = 24
    /// Bytes of code the watch keeps.
    public static let codeMax = 400
    public static let keys = (1...count).map { "card\($0)" }
    /// To the running Wallet: the cards on the phone changed, sync now.
    public static let changed = Data("w1s".utf8)
}

public enum WalletKind: String, CaseIterable, Sendable {
    case qr, code128, pdf417
}

/// Why a value is not a card. The first four are the watch's (`Problem::code` in its report); the rest only the phone
/// can tell before saving.
public enum WalletProblem: Int, Error, Equatable, Sendable {
    /// No `qr|`, `code128|` or `pdf417|` at the start: a code saved on its own, say.
    case type = 1
    /// No code after the title.
    case code = 2
    /// Over `WalletCards.codeMax` bytes of code.
    case long = 3
    /// The watch can't draw it: Code 128 too long for the screen.
    case draw = 4
    /// Code 128 holds printable ASCII only.
    case characters = 101
    /// A `|` in the title, or over `WalletCards.titleMax` bytes.
    case title = 102
}

public struct WalletCard: Equatable, Sendable {
    public var kind: WalletKind
    public var title: String
    public var code: String

    public init(kind: WalletKind, title: String, code: String) {
        self.kind = kind
        self.title = title
        self.code = code
    }

    /// What the store holds for it.
    public var value: Data { Data("\(kind.rawValue)|\(title)|\(code)".utf8) }

    /// Why it can't be saved as it is, nil when the watch will draw it.
    public var problem: WalletProblem? {
        if title.contains("|") || title.utf8.count > WalletCards.titleMax { return .title }
        if code.isEmpty { return .code }
        if code.utf8.count > WalletCards.codeMax { return .long }
        return drawProblem
    }

    /// The watch's own check after a sync (main.rs `check`): only Code 128 can fail to draw.
    var drawProblem: WalletProblem? {
        guard kind == .code128 else { return nil }
        guard let n = code128Values(Array(code.utf8)) else { return .characters }
        return code128Fits(modules: 11 * n + 13) ? nil : .draw
    }

    /// A stored value as the watch reads it: a card, nil for `delete` (an empty place), or why it isn't one.
    public static func parse(_ value: Data) -> Result<WalletCard?, WalletProblem> {
        if value == Data("delete".utf8) { return .success(nil) }
        let bytes = [UInt8](value)
        let parts = bytes.split(separator: UInt8(ascii: "|"), maxSplits: 2, omittingEmptySubsequences: false)
        let kind: WalletKind
        switch String(decoding: parts[0], as: UTF8.self) {
        case "qr", "QR": kind = .qr
        case "code128", "128": kind = .code128
        case "pdf417", "pdf": kind = .pdf417
        default: return .failure(.type)
        }
        guard parts.count == 3, !parts[2].isEmpty else { return .failure(.code) }
        guard parts[2].count <= WalletCards.codeMax else { return .failure(.long) }
        // the watch trims spaces around the title and keeps at most 24 bytes of it, cut at a character
        var title = String(decoding: parts[1], as: UTF8.self).trimmingCharacters(in: .init(charactersIn: " "))
        while title.utf8.count > WalletCards.titleMax { title.removeLast() }
        let card = WalletCard(kind: kind, title: title, code: String(decoding: parts[2], as: UTF8.self))
        if card.drawProblem != nil { return .failure(.draw) }
        return .success(card)
    }

    /// A card to start fixing a value that isn't one from: its parts where they can be told apart, else the whole
    /// value as the code of a QR card.
    public static func repair(_ value: Data) -> WalletCard {
        let text = String(decoding: value, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = text.split(separator: "|", maxSplits: 2, omittingEmptySubsequences: false).map(String.init)
        let kinds: [String: WalletKind] = ["qr": .qr, "code128": .code128, "128": .code128, "pdf417": .pdf417, "pdf": .pdf417]
        if parts.count == 3, let kind = kinds[parts[0].lowercased()] {
            return WalletCard(kind: kind, title: parts[1], code: parts[2])
        }
        if parts.count == 2, let kind = kinds[parts[0].lowercased()] {
            return WalletCard(kind: kind, title: parts[1], code: "")
        }
        return WalletCard(kind: .qr, title: "", code: text)
    }
}

/// What Wallet on the watch says after each sync (`w1r`): how many cards it holds, and per key the watch's reason it
/// couldn't read that value.
public struct WalletReport: Equatable, Sendable {
    public let cards: Int
    public let problems: [WalletProblem?]

    public static let prefix = Data("w1r".utf8)

    public init?(_ message: Data) {
        let m = [UInt8](message)
        guard m.count == 3 + 1 + WalletCards.count, Data(m[0..<3]) == Self.prefix else { return nil }
        cards = Int(m[3])
        problems = m[4...].map { $0 == 0 ? nil : WalletProblem(rawValue: Int($0)) }
    }

    public init(cards: Int, problems: [WalletProblem?]) {
        self.cards = cards
        self.problems = problems
    }
}

// MARK: Code 128, as the watch encodes and places it (code128.rs `values`, layout.rs `bars`)

/// The number of symbol values, start and check included; nil outside printable ASCII or over 80 characters.
func code128Values(_ text: [UInt8]) -> Int? {
    guard !text.isEmpty, text.count <= 80, text.allSatisfy({ (32...126).contains($0) }) else { return nil }
    func digits(_ i: Int) -> Int { text[i...].prefix { (48...57).contains($0) }.count }
    var n = 1
    var i = 0
    let run = digits(0)
    var inC = run >= 4 && run % 2 == 0
    while i < text.count {
        let run = digits(i)
        if inC {
            if run >= 2 {
                n += 1
                i += 2
                continue
            }
            n += 1
            inC = false
        }
        let worth = i + run == text.count ? 4 : 6
        if run >= worth {
            if run % 2 == 1 {
                n += 1
                i += 1
            }
            n += 1
            inC = true
            continue
        }
        n += 1
        i += 1
    }
    return n + 1
}

/// A one-row code `modules` wide fits the round screen at one pixel per module, with its quiet zone, bars at least
/// 80 px tall, below the title.
func code128Fits(modules w: Int) -> Bool {
    let (c, r, top, quiet, barMin) = (233, 229, 96, 10, 80)
    let bw = w + 2 * quiet
    let h = max(barMin, bw * 15 / 100)
    let cy = max(c, top + h / 2 + h % 2)
    let fits = { (dy: Int) in (bw / 2 + bw % 2) * (bw / 2 + bw % 2) + dy * dy <= r * r }
    return fits(cy - h / 2 - c) && fits(cy + h / 2 + h % 2 - c)
}
