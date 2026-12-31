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


/// The store's load state and the 64-byte header reader, against a made-up fmc.tools.
@MainActor @Suite(.serialized) struct StoreAppsLoadTests {
    private func makeStore() -> StoreApps {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [FakeStore.self]
        let session = URLSession(configuration: config)
        let headers = HeaderFetcher(configuration: config)
        return StoreApps(session: session, headerFetcher: headers)
    }

    @Test func aWorkingLoadSetsLoadedAndReadsHeaders() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar"), ("notes", "Notes")])
        let store = makeStore()
        await store.load()
        #expect(store.loaded)
        #expect(!store.loading)
        #expect(store.error == nil)
        #expect(store.all.map(\.slug) == ["calendar", "notes"])
        #expect(store.headers.count == 2)
        #expect(store.headers["calendar"]?.version == 1024)
        #expect(FakeStore.state.listRequests == 1)
        #expect(FakeStore.state.headerRequests == 2)
        #expect(FakeStore.state.rangeHeaders.allSatisfy { $0 == "bytes=0-63" })
    }

    @Test func aFailedInitialLoadSetsAnErrorAndALaterLoadClearsIt() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar")], listStatus: 503)
        let store = makeStore()
        await store.load()
        #expect(!store.loaded)
        #expect(!store.loading)
        #expect(store.error != nil)
        #expect(store.all.isEmpty)

        FakeStore.state.listStatus = 200
        await store.load()
        #expect(store.loaded)
        #expect(store.error == nil)
        #expect(store.all.map(\.slug) == ["calendar"])
    }

    @Test func anEmptySuccessIsNotAnError() async {
        FakeStore.state = .init(apps: [])
        let store = makeStore()
        await store.load()
        #expect(store.loaded)
        #expect(store.error == nil)
        #expect(store.all.isEmpty)
    }

    @Test func concurrentLoadsShareOneRequest() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar")], listDelay: 0.25)
        let store = makeStore()
        async let first: Void = store.load()
        async let second: Void = store.load()
        async let third: Void = store.load(force: true)
        _ = await (first, second, third)
        #expect(FakeStore.state.listRequests == 1)
        #expect(store.loaded)
        #expect(store.all.map(\.slug) == ["calendar"])
    }

    @Test func aFailedRefreshKeepsTheOldListings() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar")])
        let store = makeStore()
        await store.load()
        #expect(store.loaded)

        FakeStore.state.listStatus = 500
        await store.load(force: true)
        #expect(store.loaded)
        #expect(!store.loading)
        #expect(store.error != nil)
        #expect(store.all.map(\.slug) == ["calendar"])

        FakeStore.state.listStatus = 200
        FakeStore.state.apps = [("notes", "Notes")]
        await store.load(force: true)
        #expect(store.error == nil)
        #expect(store.all.map(\.slug) == ["notes"])
    }

    @Test func headerFetchesAreBounded() async {
        let apps = (0..<18).map { ("app\($0)", "App \($0)") }
        FakeStore.state = .init(apps: apps, packageDelay: 0.05)
        let store = makeStore()
        await store.load()
        #expect(store.headers.count == 18)
        #expect(FakeStore.state.headerRequests == 18)
        #expect(FakeStore.state.maxActivePackages <= StoreApps.headerConcurrency)
        #expect(FakeStore.state.maxActivePackages > 1)
    }

    @Test func aTwoHundredPackageStopsAtTheHeader() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar")], ignoreRange: true)
        let store = makeStore()
        await store.load()
        #expect(store.headers["calendar"]?.version == 1024)
        // The rest of the package is never needed; the fetch stops after the first 64 bytes.
        for _ in 0..<100 where FakeStore.state.stoppedPackages == 0 {
            try? await Task.sleep(for: .milliseconds(10))
        }
        #expect(FakeStore.state.stoppedPackages > 0)
        #expect(FakeStore.state.fullPackagesSent == 0)
    }

    @Test func aWrongRangeStatusPutsNoHeader() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar")], packageStatus: 416)
        let store = makeStore()
        await store.load()
        #expect(store.loaded)
        #expect(store.headers.isEmpty)
    }

    @Test func aPartialResponseNeedsBytesFromZero() async {
        FakeStore.state = .init(apps: [("calendar", "Calendar")], wrongContentRange: true)
        let store = makeStore()
        await store.load()
        #expect(store.loaded)
        #expect(store.headers.isEmpty)
    }
}

/// fmc.tools' store list and package endpoints, for StoreApps' load and header tests.
private final class FakeStore: URLProtocol {
    struct State {
        var listStatus = 200
        var apps: [(slug: String, name: String)] = []
        var listDelay: TimeInterval = 0
        var packageDelay: TimeInterval = 0
        var ignoreRange = false
        var packageStatus: Int? = nil
        var wrongContentRange = false
        var listRequests = 0
        var headerRequests = 0
        var rangeHeaders: [String?] = []
        var activePackages = 0
        var maxActivePackages = 0
        var stoppedPackages = 0
        var fullPackagesSent = 0

        init(apps: [(slug: String, name: String)] = [], listStatus: Int = 200, listDelay: TimeInterval = 0,
             packageDelay: TimeInterval = 0, ignoreRange: Bool = false, packageStatus: Int? = nil,
             wrongContentRange: Bool = false) {
            self.apps = apps
            self.listStatus = listStatus
            self.listDelay = listDelay
            self.packageDelay = packageDelay
            self.ignoreRange = ignoreRange
            self.packageStatus = packageStatus
            self.wrongContentRange = wrongContentRange
        }
    }

    private static let lock = NSLock()
    nonisolated(unsafe) private static var _state = State()
    static var state: State {
        get { lock.withLock { _state } }
        set { lock.withLock { _state = newValue } }
    }

    private let flagLock = NSLock()
    private var stopped = false
    private var ended = false
    private var counted = false

    override class func canInit(with request: URLRequest) -> Bool { request.url?.host() == "fmc.tools" }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func stopLoading() {
        flagLock.lock()
        stopped = true
        flagLock.unlock()
        endPackage(stopped: true)
    }

    override func startLoading() {
        let path = request.url!.path()
        if path == "/api/collections/apps/records" {
            let s = Self.mutate { s in
                s.listRequests += 1
                return (s.listStatus, s.apps, s.listDelay)
            }
            let (status, apps, delay) = s
            guard status == 200 else {
                reply(status, Data("{}".utf8))
                return
            }
            let items = apps.map {
                ["id": $0.slug, "collectionId": "c", "slug": $0.slug, "name": $0.name, "icon": "", "package": "app.wp2app"]
            }
            let data = try! JSONSerialization.data(withJSONObject: ["items": items])
            send(status: 200, headers: ["Content-Type": "application/json"], body: data, after: delay)
        } else if path.hasPrefix("/api/files/") {
            startPackage(path: path)
        } else {
            reply(404, Data("{}".utf8))
        }
    }

    private func startPackage(path: String) {
        let slug = path.split(separator: "/").dropFirst(3).first.map(String.init) ?? "app"
        let range = request.value(forHTTPHeaderField: "Range")
        let s = Self.mutate { s in
            s.headerRequests += 1
            s.rangeHeaders.append(range)
            s.activePackages += 1
            s.maxActivePackages = max(s.maxActivePackages, s.activePackages)
            _ = s
            return (s.packageDelay, s.ignoreRange, s.packageStatus, s.wrongContentRange)
        }
        counted = true
        flagLock.lock()
        let alreadyStopped = stopped
        flagLock.unlock()
        if alreadyStopped {
            endPackage(stopped: false)
            return
        }
        let header = packageHeader(name: slug, version: 1024)
        let (delay, ignoreRange, status, wrongRange) = s

        if let status {
            DispatchQueue.global().asyncAfter(deadline: .now() + delay) { [weak self] in
                guard let self, !self.isStopped else { return }
                self.reply(status, Data("{}".utf8))
                self.endPackage(stopped: false)
            }
            return
        }
        if ignoreRange {
            // A server ignoring Range: send the headers and the beginning of the package, then the rest later.
            // The fetcher should keep only the 64-byte header and cancel before the rest goes out.
            let full = header + Data(repeating: 0x55, count: 4096)
            let response = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil,
                                           headerFields: ["Content-Length": "\(full.count)"])!
            DispatchQueue.global().async { [weak self] in
                guard let self, !self.isStopped else { return }
                self.client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
                self.client?.urlProtocol(self, didLoad: full.prefix(1024))
                DispatchQueue.global().asyncAfter(deadline: .now() + 0.15) { [weak self] in
                    guard let self, !self.isStopped else { return }
                    Self.mutate { $0.fullPackagesSent += 1 }
                    self.client?.urlProtocol(self, didLoad: full.dropFirst(1024))
                    self.client?.urlProtocolDidFinishLoading(self)
                    self.endPackage(stopped: false)
                }
            }
            return
        }
        let contentRange = wrongRange ? "bytes 64-127/8192" : "bytes 0-63/8192"
        let response = HTTPURLResponse(url: request.url!, statusCode: 206, httpVersion: nil,
                                       headerFields: ["Content-Range": contentRange])!
        DispatchQueue.global().asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self, !self.isStopped else { return }
            self.client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            self.client?.urlProtocol(self, didLoad: header)
            self.client?.urlProtocolDidFinishLoading(self)
            self.endPackage(stopped: false)
        }
    }

    private var isStopped: Bool {
        flagLock.lock()
        defer { flagLock.unlock() }
        return stopped
    }

    private func endPackage(stopped wasStopped: Bool) {
        flagLock.lock()
        guard counted, !ended else { flagLock.unlock(); return }
        ended = true
        flagLock.unlock()
        Self.mutate { s in
            s.activePackages -= 1
            if wasStopped { s.stoppedPackages += 1 }
        }
    }

    private static func mutate<T>(_ body: (inout State) -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body(&_state)
    }

    private func send(status: Int, headers: [String: String], body: Data, after delay: TimeInterval) {
        let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: headers)!
        let send = { [weak self] in
            guard let self, !self.isStopped else { return }
            self.client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            self.client?.urlProtocol(self, didLoad: body)
            self.client?.urlProtocolDidFinishLoading(self)
        }
        if delay > 0 { DispatchQueue.global().asyncAfter(deadline: .now() + delay, execute: send) } else { send() }
    }

    private func reply(_ status: Int, _ data: Data) {
        send(status: status, headers: ["Content-Type": "application/json"], body: data, after: 0)
    }

    private func packageHeader(name: String, version: UInt32) -> Data {
        var b = [UInt8](repeating: 0, count: 64)
        for (i, c) in "WP2A".utf8.enumerated() { b[i] = c }
        for (i, c) in name.utf8.prefix(24).enumerated() { b[8 + i] = c }
        for i in 0..<4 {
            b[32 + i] = UInt8((version >> (8 * UInt32(i))) & 0xff)
            b[36 + i] = UInt8((8192 >> (8 * UInt32(i))) & 0xff)
        }
        return Data(b)
    }
}
