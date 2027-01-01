import Foundation
import Testing
@testable import FMC_Companion

struct AppOrderTests {
    @MainActor @Test func movingARowKeepsEveryAppOnTheWatchInTheSavedOrder() {
        let defaults = UserDefaults.standard
        let oldWatch = defaults.string(forKey: "watch")
        let oldOrder = defaults.dictionary(forKey: "app-order")
        defer {
            if let oldWatch { defaults.set(oldWatch, forKey: "watch") } else { defaults.removeObject(forKey: "watch") }
            if let oldOrder { defaults.set(oldOrder, forKey: "app-order") } else { defaults.removeObject(forKey: "app-order") }
        }
        let order = AppOrder()
        order.watch = "app-order-test-\(UUID().uuidString)"
        let apps = ["clock", "timer", "weather", "notes"].enumerated().map {
            WatchApp(name: $0.element, header: nil, slot: $0.offset)
        }
        order.move(IndexSet(integer: 1), to: 4, in: apps)
        #expect(order.names == ["clock", "weather", "notes", "timer"])
        #expect(order.unsent)
    }
}
