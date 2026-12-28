import Foundation
import WireKit
import Testing
@testable import FMC_Companion

/// Same case as android StoreAppsTest.kt.
struct StoreAppsTests {
    @Test func aFigosAppDoesNotTakeAnothersName() {
        let watch = StoreApps.Listing(id: "a", slug: "calendar", name: "Calendar", icon: nil, package: nil)
        let figos = StoreApps.Listing(id: "b", slug: "agenda", name: "Calendar", icon: nil, package: nil, device: "figos")
        for all in [[watch, figos], [figos, watch]] {
            let m = StoreApps.index(all)
            #expect(m["calendar"]?.id == "a")
            #expect(m["agenda"]?.id == "b")
        }
    }
}

struct AppRemovalTests {
    let watch = UUID()
    let stub = Stub(version: 14, abiMinor: 4)
    let app = PackageHeader(kind: 0, name: "clock", version: 1, crc: 42)

    @Test func nativeRemovalRequiresTheSameWatchAndBuildInTheSameSlot() throws {
        var state = LoaderState(stub: stub, loader: nil, apps: [1: app])
        let row = try #require(WatchApp.onWatch(state).first)
        let target = AppRemoval(app: row, watchID: watch)
        #expect(target.matches(watch, state))
        #expect(!target.matches(UUID(), state))
        #expect(!target.matches(nil, state))
        #expect(!AppRemoval(app: row, watchID: nil).matches(nil, state))
        #expect(!target.matches(watch, nil))
        state.apps[1]?.crc = 43
        #expect(!target.matches(watch, state))
        state.apps = [0: app, 1: PackageHeader(kind: 0, name: "other", version: 1)]
        #expect(!target.matches(watch, state))
        state.apps[1] = nil
        #expect(!target.matches(watch, state))
        state.apps[1] = app
        state.figos = true
        #expect(!target.matches(watch, state))
    }

    @MainActor @Test func figosRefreshNeverTreatsTheListIndexAsANativeSlot() throws {
        let clock = FigosApp(id: "clock", name: "Clock", bytes: 50, version: 1)
        var state = LoaderState(stub: stub, loader: nil, apps: [:], figos: true, figosApps: [clock])
        let model = WatchModel()
        model.didRead(state, from: watch)
        model.phase = .checking
        #expect(model.loader == nil)
        let row = try #require(WatchApp.onWatch(model.listedLoader).first)
        let target = AppRemoval(app: row, watchID: model.listedWatchID)
        state.figosApps = nil
        #expect(!target.matches(watch, state))
        state.figosApps = [FigosApp(id: "other", name: "Other", bytes: 50, version: 1)]
        #expect(!target.matches(watch, state))
        state.figosApps?.append(clock)
        #expect(target.matches(watch, state))
        #expect(!target.matches(UUID(), state))
        state.figosApps?[1].version = 2
        #expect(!target.matches(watch, state))
        #expect(!target.matches(watch, LoaderState(stub: stub, loader: nil, apps: [0: app])))
    }
}
