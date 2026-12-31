import Foundation
import Testing
import WireKit
@testable import FMC_Companion

@MainActor
struct WatchModelTests {
    enum TestError: Error, LocalizedError {
        case failed
        var errorDescription: String? { "No watch" }
    }

    /// Checks that overlap share one read and all see its result.
    @Test func concurrentChecksJoinOneRead() async {
        var reads = 0
        var release: CheckedContinuation<Void, Never>?
        let model = WatchModel {
            reads += 1
            await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in release = c }
            return (nil, nil)
        }
        let first = Task { await model.check() }
        while release == nil { await Task.yield() }
        let second = Task { await model.check() }
        let third = Task { await model.check() }
        for _ in 0..<3 { await Task.yield() }
        #expect(reads == 1)
        #expect(model.phase == .checking)

        release?.resume()
        release = nil
        await first.value
        await second.value
        await third.value
        #expect(reads == 1)
        #expect(model.phase == .checked(nil))
        #expect(model.listedWatchID == nil)
        #expect(model.lastLoader == nil)

        // Once done, the next check reads again.
        let next = Task { await model.check() }
        while release == nil { await Task.yield() }
        release?.resume()
        release = nil
        await next.value
        #expect(reads == 2)
    }

    /// A cancelled waiter still returns when the shared read finishes.
    @Test func cancelledWaiterReturnsAfterTheSharedRead() async {
        var reads = 0
        var release: CheckedContinuation<Void, Never>?
        let model = WatchModel {
            reads += 1
            await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in release = c }
            return (nil, nil)
        }
        let first = Task { await model.check() }
        while release == nil { await Task.yield() }
        let waiter = Task { await model.check() }
        for _ in 0..<3 { await Task.yield() }
        waiter.cancel()
        #expect(model.phase == .checking)

        release?.resume()
        release = nil
        await first.value
        await waiter.value
        #expect(reads == 1)
        #expect(model.phase == .checked(nil))
    }

    /// A failed read fails every caller and leaves the failure phase.
    @Test func failedReadIsShared() async {
        var reads = 0
        var release: CheckedContinuation<Void, Never>?
        let model = WatchModel {
            reads += 1
            await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in release = c }
            throw TestError.failed
        }
        let first = Task { await model.check() }
        while release == nil { await Task.yield() }
        let second = Task { await model.check() }
        for _ in 0..<3 { await Task.yield() }

        release?.resume()
        release = nil
        await first.value
        await second.value
        #expect(reads == 1)
        #expect(model.phase == .failed("No watch"))
    }
}
