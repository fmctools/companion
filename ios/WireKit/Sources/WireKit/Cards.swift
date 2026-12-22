import Foundation

// The cards left of the watch face (what Nothing X calls widgets): stock command 0x906D, port of cmf-watch-sdk
// src/wp2apps/cards.py; docs/recon.md "Widget cards" there. One list, read and written whole. It needs the stock
// session, as the dial list does: the watch doesn't take it under K.

/// A tile on a card. `param` belongs to the widget: the app slot + 1 for `CardFormat.appWidget`, 0 its "Apps" tile.
public struct CardWidget: Hashable, Sendable {
    public var id: UInt8, param: UInt16
    public init(id: UInt8, param: UInt16 = 0) { (self.id, self.param) = (id, param) }
}

public enum Card: Hashable, Sendable {
    /// 1…4 tiles.
    case widgets([CardWidget])
    /// A whole stock view, or a watch app's page.
    case view(UInt16)
    /// Watch 3 Pro: a stock view by the number its firmware maps to one.
    case mapped(UInt16)
}

public struct CardList: Equatable, Sendable {
    /// The watch's `cycle_scrolling_sw`. It changes nothing in the emulator, so the page only hands it back.
    public var wrap: Bool
    public var cards: [Card]
    public init(wrap: Bool, cards: [Card]) { (self.wrap, self.cards) = (wrap, cards) }

    public static let maxCards = 8, maxWidgets = 4
}

public struct TilePlace: Equatable, Sendable {
    public let col, row: Int
    public let wide: Bool
}

public enum CardError: Error, Equatable {
    /// A reply this app can't read whole: writing the list back would lose the rest.
    case unreadable
    /// More cards, tiles or a larger number than the watch takes.
    case invalid
    case refused
}

/// How a model writes the list (`Wire` in cards.py, `Fmt` in its fw/wp2-core/src/cards.rs).
public struct CardFormat: Equatable, Sendable {
    let paramBytes: Int
    /// The stub's own widget: a watch app's card, or the Apps menu.
    public let appWidget: UInt8
    /// `pageView + slot`: that app as a whole page.
    public let pageView: UInt16
    let mapped: Bool
    /// How many cards the pager shows: the Watch Pro 2 stores 8 and shows 7.
    public let shown: Int
    /// The grid on the 466 px panel: where it starts, a small tile's side, the gap.
    public let origin, tile, gap: Int
    /// The first stub with the app widget.
    public let appStub: UInt32

    public static let pro2 = CardFormat(paramBytes: 1, appWidget: 0x40, pageView: 0xF8, mapped: false,
                                        shown: 7, origin: 61, tile: 166, gap: 12, appStub: 5)
    public static let pro3 = CardFormat(paramBytes: 2, appWidget: 0x18, pageView: 0x151, mapped: true,
                                        shown: 8, origin: 46, tile: 180, gap: 14, appStub: 32)

    /// `device`: `watchDevice`'s id.
    public static func of(_ device: String) -> CardFormat { device == "watch_3_pro" ? .pro3 : .pro2 }

    /// Where the watch puts each tile (wide or not) of a card: two rows in list order, a wide one ends its row. It
    /// doesn't move down after a lone small one: it runs off the screen there. nil: more than two rows.
    public static func places(wide: [Bool]) -> [TilePlace]? {
        guard wide.count <= CardList.maxWidgets else { return nil }
        var col = 0, row = 0, out: [TilePlace] = []
        for w in wide {
            guard row < 2 else { return nil }
            out.append(TilePlace(col: col, row: row, wide: w))
            if w || col > 0 { (col, row) = (0, row + 1) } else { col = 1 }
        }
        return out
    }

    /// The order nearest to this one that the watch shows whole: as it is, or the wide ones first. nil: too many tiles.
    public static func arrange(wide: [Bool]) -> [Int]? {
        let all = Array(wide.indices)
        for order in [all, all.filter { wide[$0] } + all.filter { !wide[$0] }] {
            if let p = places(wide: order.map { wide[$0] }), !p.contains(where: { $0.wide && $0.col > 0 }) { return order }
        }
        return nil
    }

    /// The small cells left on a card, the one the watch fills next first.
    public static func free(wide: [Bool]) -> [TilePlace] {
        guard let taken = places(wide: wide) else { return [] }
        return [(0, 0), (1, 0), (0, 1), (1, 1)].filter { col, row in !taken.contains { $0.row == row && ($0.wide || $0.col == col) } }
            .map { TilePlace(col: $0.0, row: $0.1, wide: false) }
    }

    /// A tile dragged to another place: before tile `at` of card `to`, or behind its last one (nil). On a card without
    /// room it swaps with the tile it is dropped on. nil: it fits neither way.
    public static func move(_ cards: [Card], card from: Int, tile: Int, to: Int, at: Int?, isWide: (CardWidget) -> Bool) -> [Card]? {
        guard cards.indices.contains(from), cards.indices.contains(to),
              case .widgets(var src) = cards[from], case .widgets(var dst) = cards[to], src.indices.contains(tile) else { return nil }
        func arranged(_ ws: [CardWidget]) -> [CardWidget]? { arrange(wide: ws.map(isWide))?.map { ws[$0] } }
        var out = cards
        let w = src.remove(at: tile)
        if from == to {
            src.insert(w, at: min(at ?? src.count, src.count))
            guard let ws = arranged(src) else { return nil }
            out[to] = .widgets(ws)
            return out
        }
        let full = dst
        dst.insert(w, at: min(at ?? dst.count, dst.count))
        if let ws = arranged(dst) {
            (out[from], out[to]) = (.widgets(src), .widgets(ws))
            return out
        }
        guard let at, full.indices.contains(at) else { return nil }
        dst = full
        dst[at] = w
        src.insert(full[at], at: tile)
        guard let a = arranged(src), let b = arranged(dst) else { return nil }
        (out[from], out[to]) = (.widgets(a), .widgets(b))
        return out
    }

    /// `01 ‖ wrap ‖ count ‖ cards`: the set request, and a get's reply.
    public func encode(_ list: CardList) throws -> Data {
        guard list.cards.count <= CardList.maxCards else { throw CardError.invalid }
        var d = Data([1, list.wrap ? 1 : 0, UInt8(list.cards.count)])
        for card in list.cards {
            switch card {
            case .widgets(let ws):
                guard (1...CardList.maxWidgets).contains(ws.count) else { throw CardError.invalid }
                d.append(contentsOf: [1, UInt8(ws.count)])
                for w in ws {
                    d.append(w.id)
                    if paramBytes == 2 { d.le(w.param) } else {
                        guard w.param <= 0xFF else { throw CardError.invalid }
                        d.append(UInt8(w.param))
                    }
                }
            case .view(let v):
                guard v > 0 else { throw CardError.invalid }
                d.append(2)
                d.le(v)
            case .mapped(let v):
                guard mapped else { throw CardError.invalid }
                d.append(3)
                d.le(v)
            }
        }
        return d
    }

    public func decode(_ reply: Data) throws -> CardList {
        let b = [UInt8](reply)
        guard b.count >= 3, b[0] == 1 else { throw CardError.unreadable }
        var at = 3, cards: [Card] = []
        func u16(_ i: Int) -> UInt16 { UInt16(b[i]) | UInt16(b[i + 1]) << 8 }
        let size = 1 + paramBytes
        for _ in 0..<b[2] {
            guard at + 2 <= b.count else { throw CardError.unreadable }
            switch b[at] {
            case 1:
                let n = Int(b[at + 1])
                guard at + 2 + size * n <= b.count else { throw CardError.unreadable }
                cards.append(.widgets((0..<n).map {
                    let i = at + 2 + size * $0
                    return CardWidget(id: b[i], param: paramBytes == 2 ? u16(i + 1) : UInt16(b[i + 1]))
                }))
                at += 2 + size * n
            case 2,
                 3 where mapped:
                guard at + 3 <= b.count else { throw CardError.unreadable }
                cards.append(b[at] == 2 ? .view(u16(at + 1)) : .mapped(u16(at + 1)))
                at += 3
            default: throw CardError.unreadable
            }
        }
        return CardList(wrap: b[1] != 0, cards: cards)
    }
}

/// The cards as the watch's screens lie: a ring with the face in it. Right of the face come the list's first cards, left of
/// it the last ones; which side a card in the middle is drawn on is only the page's choice. Both watches do so whatever `wrap` says (emulator).
public struct CardStrip<T> {
    /// From left to right, the face not counted.
    public var cards: [T]
    /// How many of them are left of the face.
    public private(set) var face: Int

    public init(stored: [T]) {
        let right = (stored.count + 1) / 2
        cards = Array(stored[right...] + stored[..<right])
        face = stored.count - right
    }

    /// The list's order.
    public var stored: [T] { Array(cards[face...] + cards[..<face]) }
    /// Its number in that order, from 1.
    public func number(_ i: Int) -> Int { (i >= face ? i - face : cards.count - face + i) + 1 }

    @discardableResult public mutating func remove(at i: Int) -> T {
        if i < face { face -= 1 }
        return cards.remove(at: i)
    }

    /// At the strip's left or right end.
    public mutating func add(_ card: T, left: Bool) {
        cards.insert(card, at: left ? 0 : cards.count)
        if left { face += 1 }
    }

    /// To the place of card `to`, on its side of the face; -1 and `cards.count` are the ends.
    public mutating func move(_ i: Int, to: Int) {
        let left = to < face, end = to >= cards.count
        let card = remove(at: i)
        cards.insert(card, at: end ? cards.count : max(to, 0))
        if left { face += 1 }
    }

    /// One place to the left or right, over the face too.
    public mutating func step(_ i: Int, right: Bool) {
        if i == (right ? face - 1 : face) { face += right ? -1 : 1; return }
        let j = i + (right ? 1 : -1)
        if cards.indices.contains(j) { cards.swapAt(i, j) }
    }
}

extension CardStrip: Equatable where T: Equatable {}

extension StockSession {
    public func cards(_ format: CardFormat) async throws -> CardList {
        try await format.decode(cardsRequest(Data([0])))
    }

    /// Replaces the list, then reads it back: the ack is `00` whatever the watch kept.
    public func setCards(_ list: CardList, _ format: CardFormat) async throws -> CardList {
        guard try await cardsRequest(format.encode(list)).first == 0 else { throw CardError.refused }
        return try await cards(format)
    }

    private func cardsRequest(_ p: Data) async throws -> Data {
        await inbox.drain()
        try await send(StockCmd.cardList, p)
        return try await next([StockCmd.cardListRep]).1
    }
}
