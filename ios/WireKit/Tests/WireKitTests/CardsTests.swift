import Foundation
import Testing
@testable import WireKit

/// Made by tools/card-vectors.py with the SDK's wp2apps.cards.
private struct CardVectors: Decodable {
    struct W: Decodable { let id: UInt8; let param: UInt16 }
    struct C: Decodable {
        let view, mapped: UInt16?
        let widgets: [W]?
        var card: Card {
            view.map(Card.view) ?? mapped.map(Card.mapped) ?? .widgets(widgets!.map { CardWidget(id: $0.id, param: $0.param) })
        }
    }
    struct L: Decodable { let wrap: Bool; let cards: [C] }
    struct Ok: Decodable { let device, hex: String; let list: L }
    struct Bad: Decodable { let device, hex: String }
    let ok: [Ok], bad: [Bad]
}

@Test func cardListsMatchSdk() throws {
    let url = Bundle.module.url(forResource: "card-vectors", withExtension: "json")!
    let v = try JSONDecoder().decode(CardVectors.self, from: Data(contentsOf: url))
    for o in v.ok {
        let f = CardFormat.of(o.device), list = CardList(wrap: o.list.wrap, cards: o.list.cards.map(\.card))
        #expect(try f.encode(list) == hex(o.hex))
        #expect(try f.decode(hex(o.hex)) == list)
    }
    for b in v.bad {
        #expect(throws: CardError.unreadable, "\(b.hex)") { try CardFormat.of(b.device).decode(hex(b.hex)) }
    }
}

@Test func cardLimits() {
    let w = CardWidget(id: 1)
    for cards: [Card] in [Array(repeating: .view(1), count: 9), [.widgets([])], [.widgets(Array(repeating: w, count: 5))],
                          [.view(0)], [.mapped(1)], [.widgets([CardWidget(id: 1, param: 256)])]] {
        #expect(throws: CardError.invalid) { try CardFormat.pro2.encode(CardList(wrap: false, cards: cards)) }
    }
}

/// The watch's side of 0x906D under a session key.
private final class CardWatch: Link, @unchecked Sendable {
    let key = Data(repeating: 5, count: 16)
    var stored = Data([1, 0, 1, 2, 0xB2, 0]), ack: UInt8 = 0
    var handler: (@Sendable (String, Data) -> Void)?
    var parser = StockParser()
    func onNotify(_ handler: @escaping @Sendable (String, Data) -> Void) { self.handler = handler }
    func write(_ uuid: String, _ f: Data) async throws {
        #expect(uuid == Uuid.cmdWrite)
        guard let (cmd, p) = try parser.feed(f, key: key) else { return }
        #expect(cmd == StockCmd.cardList)
        if p != Data([0]), ack == 0 { stored = p }
        for f in stockFrames(StockCmd.cardListRep, p == Data([0]) ? stored : Data([ack]), key: key) {
            handler?(Uuid.cmdNotify, f)
        }
    }
}

@Test func cardsReadAndWrite() async throws {
    let w = CardWatch()
    let s = StockSession(link: w, key: w.key)
    var list = try await s.cards(.pro2)
    #expect(list == CardList(wrap: false, cards: [.view(0xB2)]))
    list.cards.insert(.widgets([CardWidget(id: 0x40, param: 1)]), at: 0)
    #expect(try await s.setCards(list, .pro2) == list)
    w.ack = 1
    await #expect(throws: CardError.refused) { try await s.setCards(list, .pro2) }
}

@Test func tilesFillTwoRows() {
    func at(_ wide: Bool...) -> [[Int]]? { CardFormat.places(wide: wide)?.map { [$0.col, $0.row] } }
    #expect(at() == [])
    #expect(at(false, false, false, false) == [[0, 0], [1, 0], [0, 1], [1, 1]])
    #expect(at(true, false, false) == [[0, 0], [0, 1], [1, 1]])
    #expect(at(false, true, false) == [[0, 0], [1, 0], [0, 1]], "the watch leaves a wide one beside a small one, cut off")
    #expect(at(true, true, false) == nil)
    #expect(at(false, false, false, false, false) == nil)
}

@Test func wideTilesGoFirstWhenTheyWouldBeCutOff() {
    #expect(CardFormat.arrange(wide: [false, false, true]) == [0, 1, 2])
    #expect(CardFormat.arrange(wide: [false, true]) == [1, 0])
    #expect(CardFormat.arrange(wide: [false, true, false]) == [1, 0, 2])
    #expect(CardFormat.arrange(wide: [false, true, true]) == nil)
    #expect(CardFormat.arrange(wide: [false, false, false, true]) == nil)
}

@Test func freeCells() {
    func at(_ wide: Bool...) -> [[Int]] { CardFormat.free(wide: wide).map { [$0.col, $0.row] } }
    #expect(at() == [[0, 0], [1, 0], [0, 1], [1, 1]])
    #expect(at(false) == [[1, 0], [0, 1], [1, 1]])
    #expect(at(true) == [[0, 1], [1, 1]])
    #expect(at(true, false) == [[1, 1]])
    #expect(at(true, true) == [])
}

@Test func draggedTiles() {
    // ids from 100 are wide
    func c(_ ids: UInt8...) -> Card { .widgets(ids.map { CardWidget(id: $0) }) }
    func move(_ cards: [Card], _ card: Int, _ tile: Int, to: Int, at: Int?) -> [Card]? {
        CardFormat.move(cards, card: card, tile: tile, to: to, at: at) { $0.id >= 100 }
    }
    #expect(move([c(1, 2, 3)], 0, 0, to: 0, at: 1) == [c(2, 1, 3)])
    #expect(move([c(1, 2, 3)], 0, 0, to: 0, at: nil) == [c(2, 3, 1)])
    #expect(move([c(1, 2), c(3)], 0, 0, to: 1, at: nil) == [c(2), c(3, 1)])
    #expect(move([c(1, 2), c(3)], 0, 0, to: 1, at: 0) == [c(2), c(1, 3)])
    #expect(move([c(1), c(3)], 0, 0, to: 1, at: nil) == [c(), c(3, 1)], "the card stays, with its slots")
    #expect(move([c(100), c(1)], 0, 0, to: 1, at: nil) == [c(), c(100, 1)], "a wide one goes first")
    #expect(move([c(1), c(2, 3, 4, 5)], 0, 0, to: 1, at: 2) == [c(4), c(2, 3, 1, 5)], "no room: a swap")
    #expect(move([c(1), c(2, 3, 4, 5)], 0, 0, to: 1, at: nil) == nil)
    #expect(move([c(1, 2, 3, 4), c(100, 101)], 0, 0, to: 1, at: 0) == nil, "the wide one has no room there")
    #expect(move([c(1), .view(5)], 0, 0, to: 1, at: nil) == nil)
}

@Test func screensAroundTheFace() {
    // "4 5|1 2 3": the face between 5 and 1
    func strip(_ n: Int) -> CardStrip<Int> { CardStrip(stored: Array(1..<(n + 1))) }
    func text(_ s: CardStrip<Int>) -> String {
        s.cards[..<s.face].map(String.init).joined(separator: " ") + "|" + s.cards[s.face...].map(String.init).joined(separator: " ")
    }
    func after(_ change: (inout CardStrip<Int>) -> Void) -> String { var s = strip(5); change(&s); return text(s) }
    #expect(text(strip(5)) == "4 5|1 2 3")
    #expect(text(strip(0)) == "|" && text(strip(1)) == "|1")
    #expect(strip(5).stored == [1, 2, 3, 4, 5])
    #expect((0..<5).map { strip(5).number($0) } == [4, 5, 1, 2, 3])
    #expect(after { $0.add(9, left: true) } == "9 4 5|1 2 3")
    #expect(after { $0.add(9, left: false) } == "4 5|1 2 3 9")
    #expect(after { $0.remove(at: 1) } == "4|1 2 3")
    #expect(after { $0.move(0, to: 1) } == "5 4|1 2 3")
    #expect(after { $0.move(1, to: 2) } == "4|1 5 2 3", "takes the place of 1, pushed left")
    #expect(after { $0.move(4, to: 0) } == "3 4 5|1 2")
    #expect(after { $0.move(2, to: -1) } == "1 4 5|2 3")
    #expect(after { $0.move(0, to: 5) } == "5|1 2 3 4")
    #expect(after { $0.step(1, right: true) } == "4|5 1 2 3", "over the face")
    #expect(after { $0.step(2, right: false) } == "4 5 1|2 3")
    #expect(after { $0.step(0, right: true) } == "5 4|1 2 3")
    #expect(after { $0.step(0, right: false) } == "4 5|1 2 3")
}
