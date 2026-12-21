import Foundation
import Testing
@testable import WireKit

// The same cases as the watch app's own tests (apps/wallet card.rs, phone.rs, main.rs), so both sides read a value
// the same way.
struct WalletCardsTests {
    func parse(_ s: String) -> Result<WalletCard?, WalletProblem> { WalletCard.parse(Data(s.utf8)) }

    @Test func cards() throws {
        #expect(try parse("qr| Gym |0123456789").get() == WalletCard(kind: .qr, title: "Gym", code: "0123456789"))
        #expect(try parse("pdf417|Flight|M1DOE/JANE|E ABC123").get()?.code == "M1DOE/JANE|E ABC123")
        #expect(try parse("code128||29999012345678").get()?.title == "")
        #expect(try parse("128|Library|29999012345678").get()?.kind == .code128)
        #expect(try parse("delete").get() == nil)
    }

    @Test func valuesThatAreNotCardsSayWhy() {
        #expect(parse("@K7Q2M9X4T1B8ZP") == .failure(.type))
        #expect(parse("ean13|Shop|123") == .failure(.type))
        #expect(parse("Gym|qr|123") == .failure(.type))
        #expect(parse("") == .failure(.type))
        #expect(parse("qr|Empty|") == .failure(.code))
        #expect(parse("qr|Gym") == .failure(.code))
        #expect(parse("qr") == .failure(.code))
        #expect(parse("qr|Big|" + String(repeating: "x", count: 401)) == .failure(.long))
        #expect((try? parse("qr|Big|" + String(repeating: "x", count: 400)).get()) != nil)
    }

    @Test func titlesAreCutAtACharacter() throws {
        let card = try parse("qr|" + String(repeating: "\u{410}", count: 13) + "|1").get()
        #expect(card?.title.count == 12)
    }

    /// The watch's limits (main.rs `code128_longest_that_draws`).
    @Test func code128LongestThatDraws() throws {
        func draws(_ s: String) -> Bool { WalletCard(kind: .code128, title: "C", code: s).problem == nil }
        #expect(draws(String(repeating: "A", count: 35)) && !draws(String(repeating: "A", count: 36)))
        #expect(draws(String(repeating: "7", count: 68)) && !draws(String(repeating: "7", count: 69)))
        #expect(WalletCard(kind: .code128, title: "C", code: String(repeating: "A", count: 80)).problem == .draw)
        #expect(parse("code128|C|" + String(repeating: "A", count: 80)) == .failure(.draw))
        #expect(WalletCard(kind: .code128, title: "C", code: "Caf\u{e9}").problem == .characters)
        #expect(draws("29999012345678") && draws("LIB-0042-7781") && draws("x 12 34567 89"))
    }

    @Test func savedValuesReadBack() throws {
        let card = WalletCard(kind: .pdf417, title: "Flight", code: "M1TESTER/ALEX|EABC123")
        #expect(String(decoding: card.value, as: UTF8.self) == "pdf417|Flight|M1TESTER/ALEX|EABC123")
        #expect(try WalletCard.parse(card.value).get() == card)
    }

    @Test func whatCantBeSaved() {
        #expect(WalletCard(kind: .qr, title: "A|B", code: "1").problem == .title)
        #expect(WalletCard(kind: .qr, title: String(repeating: "w", count: 25), code: "1").problem == .title)
        #expect(WalletCard(kind: .qr, title: "Gym", code: "").problem == .code)
        #expect(WalletCard(kind: .pdf417, title: "", code: String(repeating: "7", count: 401)).problem == .long)
        #expect(WalletCard(kind: .qr, title: "Gym", code: "@K7Q2M9X4T1B8ZP").problem == nil)
    }

    @Test func repairs() {
        #expect(WalletCard.repair(Data("@K7Q2M9X4T1B8ZP\n".utf8)) == WalletCard(kind: .qr, title: "", code: "@K7Q2M9X4T1B8ZP"))
        #expect(WalletCard.repair(Data("QR|Gym|".utf8)) == WalletCard(kind: .qr, title: "Gym", code: ""))
        #expect(WalletCard.repair(Data("code128|Library".utf8)) == WalletCard(kind: .code128, title: "Library", code: ""))
    }

    @Test func theWatchsReport() {
        let r = WalletReport(Data("w1r".utf8) + Data([1, 1, 0, 0, 3, 0, 0, 0, 4]))
        #expect(r == WalletReport(cards: 1, problems: [.type, nil, nil, .long, nil, nil, nil, .draw]))
        #expect(WalletReport(Data("w1r".utf8) + Data([1])) == nil)
        #expect(WalletReport(Data("r1x".utf8) + Data(repeating: 0, count: 9)) == nil)
    }
}
