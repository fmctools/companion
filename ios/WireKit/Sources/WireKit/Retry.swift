import Foundation

// Reading the watch again: after a firmware is sent (it installs and restarts for minutes) and when the link comes
// back. Pure, so the timing is tested without a watch.

/// Waits `every`, then tries; again until `attempt` says true or `limit` has gone by (counting the waits). true when
/// an attempt did. A cancelled wait ends it with false.
public func retry(every: Duration, for limit: Duration,
                  sleep: (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
                  _ attempt: () async -> Bool) async -> Bool {
    var waited = Duration.zero
    while waited + every <= limit {
        do { try await sleep(every) } catch { return false }
        waited += every
        if await attempt() { return true }
    }
    return false
}

/// A read after a firmware was sent is the watch back from its restart. `stub`: the one sent (0: stock, no loader), and
/// exactly that: a move from Cinder (stub 14) to FMC (13) goes down. nil: a firmware from a file, whose stub nobody
/// knows. Then the watch must have been gone since (`away`: a read failed), or run something else than it `was`, as it
/// can answer once more from the old firmware before it restarts.
public func cameBack(stub: UInt32?, was: LoaderState?, now: LoaderState?, away: Bool) -> Bool {
    if let stub { return (now?.stub.version ?? 0) == stub }
    return away || was?.stub != now?.stub || was?.figos != now?.figos
}

/// A read of the watch on a link that came back: only when the user has read it before (not `idle`), none runs, no
/// firmware restart is being waited for, and the last read began at least `gap` ago.
public func recheckDue(idle: Bool, busy: Bool, last: Date?, now: Date, gap: TimeInterval = 30) -> Bool {
    !idle && !busy && last.map { now.timeIntervalSince($0) >= gap } ?? true
}

/// How many installs, face and firmware sessions have the watch: the phone's listener stays off until the last one is
/// done, whatever else asks it to start meanwhile.
public struct WatchHolds: Sendable {
    private var count = 0
    public init() {}
    public var free: Bool { count == 0 }
    public mutating func take() { count += 1 }
    public mutating func release() { count = max(0, count - 1) }
}
