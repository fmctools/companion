import Foundation

// Which watch, on which firmware, a face is safe on (fmc_frontend editor/core/format/compat.ts assertWatchCompat):
// by its procedural widgets (0x82 with a 0x5c body), and on a Watch Pro 2 by the Watch 3 Pro's image formats.
//
// Both firmwares look a widget's type (u16) up in a table: the Watch Pro 2 knows 0…3, the Watch 3 Pro 0…7, and a
// type past the table boot-loops the watch. cmf-watch-sdk stub 12 draws 4…7 on a Watch Pro 2 (the animated faces'
// clips and rings). Read from the raw bytes the way the firmware's parser does, not through parseBin: it reads the
// image list at a fixed offset, so a type 4 with a short struct "has images" on the watch with none in the tree.

/// The stub release that draws widget types 4…7 on a Watch Pro 2 (`PRO2_FACES_STUB`).
public let pro2FacesStub: UInt32 = 12
/// Decoded bytes a screen is known to load on a Watch Pro 2 (`PRO2_TESTED_BYTES`); not its limit, which is unknown.
public let pro2TestedBytes = 1_955_000

struct ProcWidget: Equatable, Decodable {
    var type: Int
    /// The firmware's first-image lookup finds a list: it creates a type 4 then.
    var hasImages: Bool
}

/// `procWidgets`: the widgets as the firmware would read them; nil when the tree can't be walked.
func procWidgets(_ data: Data) -> [ProcWidget]? {
    let d = [UInt8](data)
    struct Unreadable: Error {}
    // past the end reads as 0, where the site's typed array reads undefined: no compare below tells them apart
    func b(_ o: Int) -> Int { o < d.count ? Int(d[o]) : 0 }
    func u16(_ o: Int) -> Int { b(o) | b(o + 1) << 8 }
    var found: [ProcWidget] = []

    func widget(_ at: Int, _ len: Int) {
        let body = at + 3
        // the firmware's search: it steps into a tag with bit 0x20 and over any other
        var i = 0
        while len > 3, i < len, body + i + 2 < d.count {
            let p = body + i, n = u16(p + 1)
            if d[p] == 0x5c, len - i >= n + 3 {
                // body+0 is the struct: its list sits at +0x15 of the node, inside it or past its end
                let list = b(body + 0x15), count = b(body + 0x16)
                let hasImages = b(body) != 0x01 || (count != 0 && list & 0xF != 0 && [0, 1, 3].contains(list >> 5))
                found.append(ProcWidget(type: u16(p + 3), hasImages: hasImages))
                return
            }
            i += 3 + (d[p] & 0x20 != 0 ? 0 : n)
        }
    }
    // layers of a screen or a group; the root's children are screens
    func walk(_ from: Int, _ end: Int, root: Bool = false) throws {
        var at = from
        while at < end {
            guard at + 3 <= end else { throw Unreadable() }
            let next = at + 3 + u16(at + 1)
            guard next <= end else { throw Unreadable() }
            let tag = d[at]
            if tag == 0x82 { widget(at, next - at - 3) }
            else if tag == 0x68 || (root && (tag == 0x21 || tag == tagAod)) { try walk(at + 3, next) }
            at = next
        }
    }

    guard d.count >= 2 * faceHeader + 3, d[faceHeader] == tagRoot else { return nil }
    let end = faceHeader + 3 + u16(faceHeader + 1)
    guard end <= d.count - faceHeader, (try? walk(faceHeader + 3, end, root: true)) != nil else { return nil }
    return found
}

/// `stockSafe`: safe on `device` without a stub that draws the Watch 3 Pro's widgets.
func stockSafe(_ w: ProcWidget, _ device: String?) -> Bool {
    if w.type <= 3 { return true }
    if device == "watch_3_pro" { return w.type <= 7 }
    // a Watch Pro 2 drops an imageless type 4 in the parser, before it gets to the table
    return device == "watch_pro_2" && w.type == 4 && !w.hasImages
}

/// `drawnFormats`: the colour formats of everything a screen can draw, the face picker's thumbnail left out.
func drawnFormats(_ screen: FaceNode, _ res: [FaceResource]) -> Set<Int> {
    var formats = Set<Int>()
    func walk(_ n: FaceNode) {
        if n.tag == tagPreview { return }
        n.images?.forEach { formats.insert(res[$0].cf) }
        n.subs?.forEach(walk)
    }
    walk(screen)
    return formats
}

/// `unpackedBytes`: a screen with A8 (14) and ETC2 (28) as cf 5, which is how a Watch Pro 2 holds them.
func unpackedBytes(_ screen: FaceNode, _ res: [FaceResource]) -> Int {
    screenBytes(screen, res.map { [14, 28].contains($0.cf) ? FaceResource(cf: 5, w: $0.w, h: $0.h, data: []) : $0 })
}

/// `assertWatchCompat`: why this face would restart this watch, on its firmware, in a loop; nil when it can go.
/// `device`: `watchDevice`'s id. `stub` is asked only when the answer depends on it (a Watch 3 Pro widget on a Watch Pro 2); nil counts as stock.
/// Run it on the bytes that go out, after `fitForWatch` and `checkFace`.
public func watchCompat(_ bin: Data, device: String?, stub: () async -> UInt32?) async -> FaceRefusal? {
    guard let widgets = procWidgets(bin) else { return .notAWatchface }
    if let w = widgets.first(where: { $0.type > 7 }) { return .unknownWidget(type: w.type) }
    if let w = widgets.first(where: { !stockSafe($0, device) }) {
        let version = device == "watch_pro_2" ? await stub() : nil
        if (version ?? 0) < pro2FacesStub { return .pro3Widget(type: w.type) }
    }
    guard device == "watch_pro_2" else { return nil }
    guard let face = try? parseBin(bin) else { return .notAWatchface }
    // nobody has seen what a Watch Pro 2 does with A8, thumbnail included: refused whatever the stub
    if face.resources.contains(where: { $0.cf == 14 }) {
        let need = face.screens.map { unpackedBytes($0, face.resources) }.max() ?? 0
        return .pro2A8(heavyBytes: need > pro2TestedBytes ? need : nil)
    }
    for s in face.screens where drawnFormats(s, face.resources).contains(28) {
        let bytes = unpackedBytes(s, face.resources)
        if bytes > pro2TestedBytes { return .pro2Etc2(bytes: bytes) }
    }
    return nil
}
