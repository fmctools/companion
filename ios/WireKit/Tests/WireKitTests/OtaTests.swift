import Foundation
import Testing
@testable import WireKit

/// Made by tools/ota-vectors.ts from fmc_frontend's own inspectOtaImage and Watch.flashFirmware.
struct OtaVectors: Decodable {
    struct Image: Decodable { let name, hex: String; let refuse: String?; let board: String?; let version_code: Int? }
    struct Flash: Decodable { let key, image: String; let notifications, writes: [[String]]; let progress: [Int] }
    let images: [Image]
    let flash: Flash

    static let shared: OtaVectors = {
        let url = Bundle.module.url(forResource: "ota-vectors", withExtension: "json")!
        return try! JSONDecoder().decode(OtaVectors.self, from: Data(contentsOf: url))
    }()
}

let ov = OtaVectors.shared

@Test func otaGateMatchesSite() {
    for i in ov.images {
        do {
            let info = try inspectOtaImage(hex(i.hex))
            #expect(i.refuse == nil, "\(i.name): the site refuses it (\(i.refuse ?? ""))")
            #expect(info.board == i.board && info.versionCode == i.version_code, "\(i.name)")
        } catch OtaError.notFlashable(let why) {
            #expect(i.refuse == "not a flashable image: \(why)", "\(i.name)")
        } catch {
            Issue.record("\(i.name): \(error)")
        }
    }
}

@Test func otaTargetIsTheWatchsBoard() throws {
    let ok = try inspectOtaImage(hex(ov.images.first { $0.name == "ok" }!.hex))
    let pro3 = try inspectOtaImage(hex(ov.images.first { $0.name == "watch_3_pro" }!.hex))
    try checkOtaTarget(ok, watchName: "CMF Watch Pro 2-1A2B")
    try checkOtaTarget(pro3, watchName: "CMF Watch 3 Pro-9A9D")
    try checkOtaTarget(pro3, watchName: "CMF Watch Pro 3-9A9D")
    #expect(throws: OtaError.self) { try checkOtaTarget(ok, watchName: "CMF Watch 3 Pro-9A9D") }
    #expect(throws: OtaError.self) { try checkOtaTarget(ok, watchName: nil) }
    #expect(throws: OtaError.self) { try checkOtaTarget(ok, watchName: "CMF Watch Pro-0001") }
    #expect(throws: OtaError.self) { try checkOtaTarget(pro3, watchName: "CMF Watch Pro 2-1A2B") }
    #expect(watchDevice("CMF Watch Pro 3-9A9D") == "watch_3_pro" && watchDevice("CMF Watch Pro 2-1A2B") == "watch_pro_2")
}

/// A picked file: whole, and for the connected watch.
@Test func otaFileGate() throws {
    func image(_ name: String) -> Data { hex(ov.images.first { $0.name == name }!.hex) }
    let pro2 = image("ok"), pro3 = image("watch_3_pro")
    #expect(try inspectOtaFile(pro2, device: "watch_pro_2").board == otaBoard)
    #expect(try inspectOtaFile(pro3, device: "watch_3_pro").board == "jx402_08")
    #expect(throws: OtaError.otherBoard("jx402_08")) { try inspectOtaFile(pro3, device: "watch_pro_2") }
    #expect(throws: OtaError.otherBoard(otaBoard)) { try inspectOtaFile(pro2, device: "watch_3_pro") }
    func broken(_ d: Data, _ device: String, _ what: String) {
        do {
            _ = try inspectOtaFile(d, device: device)
            Issue.record("\(what): taken")
        } catch OtaError.notFlashable {} catch { Issue.record("\(what): \(error)") }
    }
    // cut anywhere: in the header, the partitions, the AGPS trailer, or by the last byte
    for n in [0, 3, 0x3FF, 0x400, 0x500, pro2.count - 64, pro2.count - 1] { broken(pro2.prefix(n), "watch_pro_2", "cut to \(n)") }
    broken(pro3.dropLast(), "watch_3_pro", "Watch 3 Pro cut by a byte")
    broken(pro2 + Data([0]), "watch_pro_2", "a byte too many")
    // one bit anywhere the watch reads code or data from
    for at in [0, 0x10, 0x60, 0x210, 0x400, pro2.count - 100] {
        var d = pro2
        d[at] ^= 1
        broken(d, "watch_pro_2", "a flipped bit at \(at)")
    }
}

/// The site's watch, replayed: A052 after 0x9052, everything else after 0x9040.
final class OtaWatch: Link, @unchecked Sendable {
    var handler: (@Sendable (String, Data) -> Void)?
    var writes: [[String]] = []
    let names = [Uuid.cmdWrite: "fff2", OtaUuid.write: "ff01"]
    let uuids = ["fff1": Uuid.cmdNotify, "ff02": OtaUuid.notify]
    var notes = ov.flash.notifications

    func onNotify(_ handler: @escaping @Sendable (String, Data) -> Void) { self.handler = handler }

    func write(_ uuid: String, _ f: Data) async throws {
        writes.append([names[uuid] ?? uuid, f.hexString])
        let cmd = UInt32(f.be16(at: 3)) << 16 | UInt32(f.be16(at: 9))
        let upTo = cmd == StockCmd.otaBeginReq ? 1 : cmd == StockCmd.otaStartReq ? notes.count : 0
        for n in notes.prefix(upTo) { handler?(uuids[n[0]]!, hex(n[1])) }
        notes.removeFirst(upTo)
    }
}

@Test func flashWritesWhatTheSiteWrites() async throws {
    let w = OtaWatch()
    let s = StockSession(link: w, key: hex(ov.flash.key))
    nonisolated(unsafe) var seen: [Int] = []
    try await s.flashFirmware(hex(ov.flash.image)) { seen.append($0) }
    #expect(w.writes == ov.flash.writes)
    #expect(seen == ov.flash.progress)
}

@Test func flashStopsOnRefusal() async throws {
    let w = OtaWatch()
    let key = hex(ov.flash.key)
    w.notes = [["fff1", stockFrames(StockCmd.otaBeginRep, Data([0]), key: key)[0].hexString]]
    let s = StockSession(link: w, key: key)
    await #expect(throws: OtaError.refused("The watch refused the update (00).")) {
        try await s.flashFirmware(hex(ov.flash.image)) { _ in }
    }
    #expect(w.writes.count == 1, "nothing after the refusal, 0x9040 least of all")
}

/// A real image through the gate: OTA_IMAGE=path swift test --filter realImage. OTA_WATCH: the watch's name.
@Test(.enabled(if: ProcessInfo.processInfo.environment["OTA_IMAGE"] != nil)) func realImage() throws {
    let d = try Data(contentsOf: URL(fileURLWithPath: ProcessInfo.processInfo.environment["OTA_IMAGE"]!))
    let info = try inspectOtaImage(d)
    try checkOtaTarget(info, watchName: ProcessInfo.processInfo.environment["OTA_WATCH"] ?? "CMF Watch Pro 2-0000")
    print("OTA_IMAGE:", info)
}

@Test func firmwareLines() {
    let cinder = firmwareLine(kind: "custom", name: "Cinder", version: "1.0.0.73-cinder.0")
    #expect(firmwareLine(kind: "custom", name: "Cinder (draft 1c1951c)", version: "1.0.0.73-cinder.1") == cinder)
    #expect(firmwareLine(kind: "patched", name: "Patched firmware (Draft)", version: "1.0.0.73-wp2.17") == "patched:Patched firmware")
    #expect(firmwareLine(kind: "patched", name: "Cinder", version: "x") != cinder, "a kind is a line apart")
    #expect(firmwareLine(kind: "stock", name: "Stock firmware", version: "1.0.0.57") != firmwareLine(kind: "stock", name: "Stock firmware", version: "1.0.0.73"))
}

/// A line's release after its draft was installed is no update: nightly builds switched off offer no downgrade.
@Test func olderVersions() {
    #expect(olderVersion("1.0.0.73-figos.9", than: "1.0.0.73-figos.10"))
    #expect(!olderVersion("1.0.0.73-figos.19", than: "1.0.0.73-figos.18"))
    #expect(!olderVersion("1.0.0.73-figos.18", than: "1.0.0.73-figos.18"))
    #expect(olderVersion("1.0.0.73-cinder", than: "1.0.0.73-cinder.1"))
}
