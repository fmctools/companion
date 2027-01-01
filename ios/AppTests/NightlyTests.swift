import Foundation
import Testing
@testable import FMC_Companion

/// The Nightly builds switch against a made-up fmc.tools. Android NightlyTest.kt has the account's half.
@MainActor @Suite(.serialized) struct NightlyTests {
    @Test(arguments: [("", false, false), ("tester", true, false), ("moderator", true, true), ("editor", false, false)])
    func roles(role: String, nightly: Bool, moderator: Bool) throws {
        let u = try JSONDecoder().decode(User.self, from: Data(#"{"id":"u","email":"","name":"","role":"\#(role)"}"#.utf8))
        #expect(u.nightly == nightly && u.isModerator == moderator)
    }

    @Test func aRecordWithoutARoleIsOrdinary() throws {
        let u = try JSONDecoder().decode(User.self, from: Data(#"{"id":"u","email":"","name":""}"#.utf8))
        #expect(!u.nightly)
    }

    /// The drafts come with the switch and go with it.
    @Test func onAndOff() async throws {
        try await signedIn(role: "") { account in
            await model.refresh(account)
            #expect(names == ["Patched firmware"])
            try await model.setNightly(true, account)
            #expect(account.user?.role == "tester")
            #expect(FakeFMC.state.patches == [#"{"role":"tester"}"#])
            #expect(names == ["Patched firmware (draft)"])
            try await model.setNightly(false, account)
            #expect(account.user?.role == "")
            #expect(FakeFMC.state.patches.last == #"{"role":""}"#)
            #expect(names == ["Patched firmware"])
        }
    }

    @Test func aRefusalLeavesTheSwitch() async throws {
        try await signedIn(role: "") { account in
            FakeFMC.state.refuses = true
            let e = await #expect(throws: AccountError.self) { try await model.setNightly(true, account) }
            #expect(e?.localizedDescription == "The requested resource wasn't found.")
            #expect(account.user?.nightly == false)
        }
    }

    /// Turned on at fmc.tools/nightly: the next check has it.
    @Test func aCheckReadsTheRole() async throws {
        try await signedIn(role: "") { account in
            FakeFMC.state.role = "tester"
            await model.refresh(account)
            #expect(account.user?.nightly == true)
            #expect(names == ["Patched firmware (draft)"])
        }
    }

    /// A check begun before the switch answers after it: its list is the old role's.
    @Test func aCheckUnderWayDoesNotWin() async throws {
        try await signedIn(role: "") { account in
            FakeFMC.state.slowList = true
            let old = Task { await model.refresh(account) }
            while FakeFMC.state.lists == 0 { try await Task.sleep(for: .milliseconds(5)) }
            try await model.setNightly(true, account)
            #expect(names == ["Patched firmware (draft)"])
            await old.value
            #expect(names == ["Patched firmware (draft)"])
            #expect(!model.checking)
        }
    }

    /// Signing out drops the account's drafts at once, without waiting for a check or a reconnect.
    @Test func signOutClearsDraftsImmediately() async throws {
        try await signedIn(role: "tester") { account in
            await model.refresh(account)
            #expect(names == ["Patched firmware (draft)"])
            account.signOut()
            #expect(names == [])
        }
    }

    /// After signing out, a check sends no token and lists only published releases.
    @Test func aSignedOutRefreshListsOnlyPublished() async throws {
        try await signedIn(role: "tester") { account in
            await model.refresh(account)
            #expect(names == ["Patched firmware (draft)"])
            account.signOut()
            await model.refresh(account)
            #expect(names == ["Patched firmware"])
        }
    }

    /// A check begun while signed in must not put drafts back after signing out.
    @Test func aSignedInCheckUnderWayDoesNotRestoreDraftsAfterSignOut() async throws {
        try await signedIn(role: "tester") { account in
            await model.refresh(account)
            #expect(names == ["Patched firmware (draft)"])
            FakeFMC.state.slowList = true
            let old = Task { await model.refresh(account) }
            while FakeFMC.state.lists < 2 { try await Task.sleep(for: .milliseconds(5)) }
            account.signOut()
            #expect(names == [])
            await old.value
            #expect(names == [])
            #expect(!model.checking)
        }
    }

    private var model: FirmwareModel { .shared }
    private var names: [String]? { model.check?.firmwares.map(\.name) }

    private func signedIn(role: String, _ body: (Account) async throws -> Void) async throws {
        let kept = Keychain.get("token")
        URLProtocol.registerClass(FakeFMC.self)
        defer {
            URLProtocol.unregisterClass(FakeFMC.self)
            Keychain.set("token", kept)
        }
        FakeFMC.state = .init(role: role)
        let account = Account()
        try await account.signIn(email: "a@example.com", password: "p")
        try await body(account)
    }
}

/// fmc.tools as far as the switch needs it: the account, its role, and the firmwares its role may see.
private final class FakeFMC: URLProtocol {
    struct State {
        var role: String
        var refuses = false
        /// The next list answers late.
        var slowList = false
        var patches: [String] = []
        var lists = 0
    }
    private static let lock = NSLock()
    nonisolated(unsafe) private static var _state = State(role: "")
    static var state: State {
        get { lock.withLock { _state } }
        set { lock.withLock { _state = newValue } }
    }

    override class func canInit(with request: URLRequest) -> Bool { request.url?.host() == "fmc.tools" }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        let path = request.url!.path(), record = { #"{"id":"u1","email":"a@example.com","name":"A","role":"\#(Self.state.role)"}"# }
        switch (request.httpMethod, path) {
        case ("POST", "/api/collections/users/auth-with-password"), ("POST", "/api/collections/users/auth-refresh"):
            reply(200, #"{"token":"T","record":\#(record())}"#)
        case ("PATCH", "/api/collections/users/records/u1"):
            guard !Self.state.refuses, request.value(forHTTPHeaderField: "Authorization") == "T" else {
                return reply(404, #"{"status":404,"message":"The requested resource wasn't found.","data":{}}"#)
            }
            let body = body()
            Self.state.patches.append(String(decoding: body, as: UTF8.self))
            Self.state.role = (try? JSONDecoder().decode([String: String].self, from: body))?["role"] ?? "?"
            reply(200, record())
        case ("GET", "/api/collections/firmwares/records"):
            let drafts = request.value(forHTTPHeaderField: "Authorization") == "T" && ["tester", "moderator"].contains(Self.state.role)
            func fw(_ id: String, _ published: Bool) -> String {
                #"{"id":"\#(id)","collectionId":"c","name":"Patched firmware","kind":"patched","version":"1","image":"i","stub":1,"published":\#(published)}"#
            }
            let list = #"{"items":[\#(((drafts ? [fw("d", false)] : []) + [fw("l", true)]).joined(separator: ","))]}"#
            let slow = Self.state.slowList
            Self.state.slowList = false
            Self.state.lists += 1
            if slow { DispatchQueue.global().asyncAfter(deadline: .now() + 0.5) { self.reply(200, list) } } else { reply(200, list) }
        default:
            reply(404, "{}")
        }
    }

    /// URLSession hands a protocol the body as a stream.
    private func body() -> Data {
        guard let s = request.httpBodyStream else { return request.httpBody ?? Data() }
        s.open()
        defer { s.close() }
        var out = Data(), buf = [UInt8](repeating: 0, count: 1024)
        while case let n = s.read(&buf, maxLength: buf.count), n > 0 { out.append(contentsOf: buf[..<n]) }
        return out
    }

    private func reply(_ status: Int, _ json: String) {
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(json.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
}
