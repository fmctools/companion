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
