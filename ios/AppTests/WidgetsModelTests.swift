import Foundation
import Testing
import WireKit
@testable import FMC_Companion

@MainActor
struct WidgetsModelTests {
    @Test func draftBelongsToOneWatch() {
        let model = WidgetsModel()
        let first = UUID()
        let layout = CardList(wrap: false, cards: [.view(0xF8)])
        model.selectWatch(first, device: "watch_pro_2")
        model.show(layout)
        model.add(.widgets([CardWidget(id: 93, param: 0)]), at: .rightEnd)
        let edited = model.cards

        model.selectWatch(first, device: "watch_pro_2")
        #expect(model.changed)
        #expect(model.cards == edited)

        model.selectWatch(UUID(), device: "watch_pro_2")
        #expect(model.onWatch != layout)
        #expect(model.cards.isEmpty)
        #expect(!model.changed)
    }

    @Test func unknownIdentityCannotReuseDraft() {
        let model = WidgetsModel()
        model.selectWatch(nil, device: "watch_pro_2")
        model.show(CardList(wrap: false, cards: [.view(0xF8)]))
        model.selectWatch(nil, device: "watch_pro_2")
        #expect(model.onWatch == nil)
        #expect(model.cards.isEmpty)
    }
}
