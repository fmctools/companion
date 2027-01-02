import Foundation
import Testing
@testable import WireKit

/// The `saved` vectors, as Android's SavedRequestsTest reads them.
private struct SavedVectors: Decodable {
    struct Call: Decodable { let note: String, message: String, status: UInt8?, method: String?, url: String?, body: String?, keep: [String]? }
    struct Keep: Decodable { let note: String, fields: [String], reply: String, cut: String }
    struct Grant: Decodable { let given: [String: Bool], cap: String, answer: Bool? }
    let calls: [Call], keep: [Keep], grants: [Grant]
}

private let url = Bundle.module.url(forResource: "rpc-vectors", withExtension: "json")!
nonisolated(unsafe) private let raw = (try! JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any])["saved"] as! [String: Any]
private func text(_ o: Any) -> String { String(decoding: try! JSONSerialization.data(withJSONObject: o), as: UTF8.self) }
private let sv = try! JSONDecoder().decode(SavedVectors.self, from: Data(text(raw).utf8))
private let store = try! savedMerge(nil, text(raw["store"]!))!

@Test func savedCalls() throws {
    for t in sv.calls {
        guard case .call(_, let method, let args)? = parseRequest(hex(t.message)) else { Issue.record("\(t.note)"); continue }
        #expect(method == RPCMethod.httpSaved)
        if let s = t.status {
            #expect(throws: RPCStatus(rawValue: s)!, "\(t.note)") { try savedCall(store, args) }
            continue
        }
        let (c, keep) = try savedCall(store, args)
        #expect(c.method == t.method && c.url.absoluteString == t.url && c.host == "ha.example.net", "\(t.note)")
        #expect(String(decoding: c.body, as: UTF8.self) == t.body, "\(t.note)")
        #expect(keep == t.keep, "\(t.note)")
    }
}

@Test func savedRefusedRequests() {
    for t in raw["bad"] as! [[String: Any]] {
        #expect(throws: RPCStatus.badRequest, "\(t["note"]!)") { try savedMerge(store, text(t["patch"]!)) }
    }
}

@Test func savedKeep() {
    for t in sv.keep { #expect(String(decoding: keepFields(Data(t.reply.utf8), t.fields), as: UTF8.self) == t.cut, "\(t.note)") }
}

@Test func savedGrants() {
    for t in sv.grants { #expect(capGrant(t.given, t.cap) == t.answer, "\(t)") }
}

@Test func savedMerging() throws {
    let one = #"{"a":{"method":"GET","url":"https://a.b/x"}}"#
    #expect(savedNames(try savedMerge(store, one)) == ["a", "desk", "dim", "find", "form", "say"])
    #expect(try savedHosts(one) == ["a.b"])
    #expect(savedNames(nil) == [])
    #expect(try savedMerge(savedMerge(nil, one), #"{"a":null,"b":null}"#) == nil, "nothing left")
    let many = Dictionary(uniqueKeysWithValues: (0..<65).map { ("r\($0)", ["method": "GET", "url": "https://a.b/x"]) })
    #expect(throws: RPCStatus.tooLarge) { try savedMerge(nil, text(many)) }
    let big = Dictionary(uniqueKeysWithValues: (0..<20).map {
        ("r\($0)", ["method": "POST", "url": "https://a.b/", "body": String(repeating: "x", count: 4000)]) })
    #expect(throws: RPCStatus.tooLarge) { try savedMerge(nil, text(big)) }
}

@Test @MainActor func savedDispatch() async throws {
    let h = FakeHost()
    h.saved = store
    h.reply = Data(#"{"state":"on","attributes":{"brightness":5},"x":"\#(String(repeating: "x", count: 5000))"}"#.utf8)
    func ask(_ method: UInt8, _ args: [UInt8]) async -> [Data] {
        await answer(Data("R1Q".utf8) + [1, method] + args, package: "ha", host: h) ?? []
    }
    let desk = [4] + Array("desk".utf8), host = "ha.example.net"
    #expect(await ask(RPCMethod.httpSaved, [4] + Array("lock".utf8)).first?[4] == RPCStatus.notFound.rawValue)
    #expect(await ask(RPCMethod.httpSaved, desk).first?[4] == RPCStatus.ask.rawValue)
    #expect(h.asked == ["ha saved:\(host)"])
    h.given["ha"] = ["saved:\(host)": true]
    let cut = try httpRecords(code: 200, body: Data(#"{"state":"on","attributes.brightness":5}"#.utf8))
    #expect(await ask(RPCMethod.httpSaved, desk) == replies(id: 1, status: .ok, records: cut), "the long reply is cut on the phone")
    #expect(h.limits == [keepDownloadMax])
    #expect(await ask(RPCMethod.http, Array("https://\(host)/".utf8)).first?[4] == RPCStatus.denied.rawValue, "the watch's own request")
    #expect(h.asked.count == 1, "and no ask for more")
    #expect(await ask(RPCMethod.httpSaved, [4] + Array("find".utf8) + [1, 0x61, 1, 0x62]).first?[4] == RPCStatus.tooLarge.rawValue)
    #expect(await ask(RPCMethod.caps, []).first?[7] == RPCMethod.httpSaved)
}
