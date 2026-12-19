import Foundation
import Testing
@testable import WireKit

@Test func accentValuesRoundTrip() {
    for i in Accent.choices.indices {
        let v = String(data: Accent.value(i)!, encoding: .utf8)!
        #expect(Accent.choice(v) == i)
    }
    #expect(Accent.choice(" teal\n") == 5)
    #expect(Accent.choice("FACE") == 0)
    #expect(Accent.choice("8") == 8)
    #expect(Accent.choice("9") == nil)
    #expect(Accent.choice("Magenta") == nil)
    #expect(Accent.value(9) == nil)
    #expect(Accent.choices.count == 9)
}

@Test func accentValueIsAValidSetting() throws {
    // the same store and limits as an fmc://set link
    for i in Accent.choices.indices {
        #expect(settingValue(String(data: Accent.value(i)!, encoding: .utf8)!) != nil)
    }
    #expect(try storageKey(Data(Accent.key.utf8)) == Accent.key)
}
