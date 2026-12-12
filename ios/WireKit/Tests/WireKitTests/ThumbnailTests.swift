import Foundation
import Testing
@testable import WireKit

@Test func aodThumbnailIsTheAlwaysOnScreens() throws {
    func px(_ v: UInt8) -> [UInt8] { (0..<16).flatMap { _ in [v, v, v, 255] } }
    func preview(_ i: Int) -> FaceNode {
        var img = FaceNode(tag: 0x08)
        (img.prefix, img.refType, img.images) = ([0, 0, 0, 0, 0], 0x01, [i])
        var p = FaceNode(tag: tagPreview)
        p.subs = [img]
        return p
    }
    func screen(_ tag: UInt8, _ i: Int) -> FaceNode {
        var s = FaceNode(tag: tag)
        s.subs = [preview(i)]
        return s
    }
    let res = try [encodePixels(px(0), 4, 4, 4), encodePixels(px(255), 4, 4, 4)]
    let name = [UInt8]("Thumb".utf8) + [UInt8](repeating: 0, count: 11)
    let both = try buildBin(FaceBin(nameRaw: name, screens: [screen(0x21, 0), screen(tagAod, 1)], resources: res))
    #expect(aodThumbnail(both) == .rgba(px(255), w: 4, h: 4))
    let mainOnly = try buildBin(FaceBin(nameRaw: name, screens: [screen(0x21, 0)], resources: res))
    #expect(aodThumbnail(mainOnly) == nil)
}
