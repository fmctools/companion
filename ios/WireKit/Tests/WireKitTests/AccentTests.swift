import Foundation
import Testing
@testable import WireKit

@Test func accentValuesRoundTrip() {
    for i in Accent.choices.indices {
        let v = String(data: Accent.value(i, pick: 1)!, encoding: .utf8)!
        #expect(Accent.choice(v) == i)
    }
    #expect(Accent.choice(" teal\n") == 5)
    #expect(Accent.choice("FACE") == 0)
    #expect(Accent.choice("8") == 8)
    #expect(Accent.choice("9") == nil)
    #expect(Accent.choice("Magenta") == nil)
    #expect(Accent.value(9, pick: 1) == nil)
    #expect(Accent.choices.count == 9)
}

@Test func accentValueIsAValidSetting() throws {
    // the same store and limits as an fmc://set link
    for i in Accent.choices.indices {
        #expect(settingValue(String(data: Accent.value(i, pick: 1)!, encoding: .utf8)!) != nil)
    }
    #expect(try storageKey(Data(Accent.key.utf8)) == Accent.key)
}

@Test func accentCustomHex() {
    #expect(Accent.hex("#22CFE0") == 0x22CFE0)
    #expect(Accent.hex(" 22cfe0 ") == 0x22CFE0)
    #expect(Accent.hex("#2CE") == 0x22CCEE)
    for bad in ["", "#", "#12345", "#1234567", "#GG0000", "123", "Teal", "Follow face"] {
        #expect(Accent.hex(bad) == nil, "\(bad)")
    }
    #expect(String(data: Accent.value(rgb: 0x22CFE0, pick: 3), encoding: .utf8) == "#22CFE0;3")
    #expect(Accent.hex(String(data: Accent.value(rgb: 0x0000FF, pick: 1), encoding: .utf8)!) == 0x0000FF)
    // a name never reads as a color, a color never as a choice
    #expect(Accent.choice("#22CFE0") == nil)
    #expect(settingValue("#22CFE0") != nil)
    // the watch drops the low bits: #800080 shows as #840084
    #expect(Accent.onWatch(0x800080) == 0x840084)
    #expect(Accent.onWatch(0xFFFFFF) == 0xFFFFFF)
    #expect(abs(Accent.contrastOnBlack(0xFFFFFF) - 21) < 0.01)
    #expect(abs(Accent.contrastOnBlack(0) - 1) < 0.01)
    for c in Accent.choices { if let rgb = c.rgb { #expect(Accent.contrastOnBlack(rgb) >= 6) } }
}

@Test func accentHexByLink() throws {
    // the # of a hex value goes in a link as %23
    let link = try #require(SettingLink.parse(URL(string: "fmc://set?app=accent&key=accent&value=%23800080")!))
    #expect(String(data: link.value, encoding: .utf8) == "#800080")
    #expect(Accent.hex(String(data: link.value, encoding: .utf8)!) == 0x800080)
}

/// The watch app ignores a value it applied before (apps/accent model.rs from_phone): every pick is a new value, so
/// the same color picked again on the phone after another one on the watch applies.
@Test func accentPickAgainIsANewValue() {
    let first = String(data: Accent.value(5, pick: Accent.nextPick(after: nil))!, encoding: .utf8)!
    let again = String(data: Accent.value(5, pick: Accent.nextPick(after: first))!, encoding: .utf8)!
    #expect(first != again)
    #expect(Accent.choice(first) == 5 && Accent.choice(again) == 5)
    #expect(Accent.nextPick(after: "Teal;9999") == 0)
    #expect(Accent.nextPick(after: "Teal") == 1)
    // the longest value fits what the watch keeps (PHONE_MAX 24)
    #expect(Accent.value(rgb: 0xFFFFFF, pick: 9999).count <= 24)
    #expect(Accent.choices.indices.allSatisfy { Accent.value($0, pick: 9999)!.count <= 24 })
}

/// What apps/accent model.rs on_watch writes (its test tells_the_phone_what_the_watch_has).
@Test func accentWhatTheWatchHas() {
    #expect(Accent.OnWatch("Teal") == Accent.OnWatch("Teal"))
    #expect(Accent.OnWatch("Teal")?.olderLoader == false)
    let refused = Accent.OnWatch("Follow face;older-loader")
    #expect(refused?.setting == "Follow face" && refused?.olderLoader == true)
    #expect(Accent.OnWatch("#840084")?.setting == "#840084")
    #expect(Accent.OnWatch("") == nil)
}
