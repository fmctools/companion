import Foundation
import Testing
import WireKit
@testable import FMC_Companion

@MainActor
struct AppUpdatesTests {
    private func listing(_ name: String) -> StoreApps.Listing {
        .init(id: name, slug: name, name: name.uppercased(), icon: nil,
              package: URL(string: "https://fmc.tools/\(name).wp2app")!)
    }

    /// Another tap or file install does nothing while an install is running.
    @Test func onlyOneInstallRunsAtATime() async {
        var calls: [String] = []
        var release: CheckedContinuation<Void, Never>?
        let updates = AppUpdates(
            listing: { ["a", "b", "c"].contains($0) ? self.listing($0) : nil },
            install: { name, _, _, _, _ in
                calls.append(name)
                await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in release = c }
            })
        let watch = WatchModel()
        let first = Task { await updates.update("a", watch) }
        while release == nil { await Task.yield() }
        #expect(updates.isBusy)

        await updates.update("b", watch)
        await updates.updateAll(["b", "c"], watch)
        await updates.installFile(URL(fileURLWithPath: "/nonexistent.wp2app"), watch)
        #expect(calls == ["a"])
        #expect(updates.error == nil)

        release?.resume()
        release = nil
        await first.value
        #expect(!updates.isBusy)
        #expect(calls == ["a"])
    }

    /// Update All keeps its queue, runs one app after another, and blocks outside taps meanwhile.
    @Test func updateAllQueuesAndRunsSequentially() async {
        var calls: [String] = []
        var gates: [CheckedContinuation<Void, Never>] = []
        let updates = AppUpdates(
            listing: { ["a", "b", "c"].contains($0) ? self.listing($0) : nil },
            install: { name, _, _, _, _ in
                calls.append(name)
                await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in gates.append(c) }
            })
        let watch = WatchModel()
        let all = Task { await updates.updateAll(["a", "b"], watch) }
        while gates.count < 1 { await Task.yield() }
        #expect(updates.isBusy)
        #expect(updates.queued == ["a", "b"])
        #expect(calls == ["a"])

        await updates.update("c", watch)
        #expect(calls == ["a"])

        gates[0].resume()
        while gates.count < 2 { await Task.yield() }
        #expect(calls == ["a", "b"])
        #expect(updates.queued == ["b"])

        gates[1].resume()
        await all.value
        #expect(calls == ["a", "b"])
        #expect(updates.queued.isEmpty)
        #expect(!updates.isBusy)
    }
}
