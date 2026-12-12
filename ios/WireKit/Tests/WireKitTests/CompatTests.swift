import Foundation
import Testing
@testable import WireKit

/// Made by tools/face-compat-vectors.ts from fmc_frontend's own assertWatchCompat and its test faces.
private struct CompatVectors: Decodable {
    struct Refuse: Decodable { let kind: String; let type: Int?; let bytes: Int?; let heavy: Bool? }
    struct Check: Decodable { let device: String?; let stub: UInt32?; let refuse: Refuse?; let asked: Bool }
    struct Case: Decodable { let name, hex: String; let widgets: [ProcWidget]?; let checks: [Check] }
    let minStub: UInt32
    let testedBytes: Int
    let faces: [Case]
}

private func kind(_ r: FaceRefusal?) -> String? {
    switch r {
    case nil: nil
    case .notAWatchface: "unreadable"
    case .unknownWidget: "unknownWidget"
    case .pro3Widget: "pro3Widget"
    case .pro2A8: "a8"
    case .pro2Etc2: "etc2Heavy"
    default: "\(r!)"
    }
}

@Test func compatRefusesAsTheSite() async throws {
    let url = Bundle.module.url(forResource: "face-compat-vectors", withExtension: "json")!
    let v = try JSONDecoder().decode(CompatVectors.self, from: Data(contentsOf: url))
    #expect(v.minStub == pro2FacesStub && v.testedBytes == pro2TestedBytes)
    for f in v.faces {
        let bin = hex(f.hex)
        #expect(procWidgets(bin) == f.widgets, "\(f.name)")
        for c in f.checks {
            var asked = false
            let r = await watchCompat(bin, device: c.device) { asked = true; return c.stub }
            let at = "\(f.name) \(c.device ?? "-") stub \(c.stub.map(String.init) ?? "-")"
            #expect(kind(r) == c.refuse?.kind && asked == c.asked, "\(at): \(String(describing: r))")
            switch r {
            case .unknownWidget(let t), .pro3Widget(let t): #expect(t == c.refuse?.type, "\(at)")
            case .pro2A8(let heavy): #expect(heavy == (c.refuse?.heavy == true ? c.refuse?.bytes : nil), "\(at)")
            case .pro2Etc2(let bytes): #expect(bytes == c.refuse?.bytes, "\(at)")
            default: break
            }
        }
    }
}
