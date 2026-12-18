import Foundation
import Testing
@testable import WireKit

@Test func settingLinkReadsAppKeyAndValue() throws {
    let s = try #require(SettingLink.parse(URL(string: "fmc://set?app=ha-remote&key=ha.url&value=https%3A%2F%2Fha.example.net")!))
    #expect(s == SettingLink(package: "ha-remote", key: "ha.url", value: Data("https://ha.example.net".utf8)))
}

@Test func settingLinkRefusesWhatItCannotStore() {
    for link in [
        "fmc://install?id=abc",                                   // another link
        "https://fmc.tools/set?app=a&key=k&value=v",               // not the app's scheme
        "fmc://set?key=k&value=v",                                 // no app
        "fmc://set?app=Ha&key=k&value=v",                          // package names are lower case
        "fmc://set?app=a&key=a%2Fb&value=v",                       // a key that is no file name
        "fmc://set?app=a&key=k",                                   // no value
        "fmc://set?app=a&key=k&value=",                            // empty
        "fmc://set?app=a&key=k&value=a%0Ab",                       // a control character
        "fmc://set?app=a&key=k&value=1&value=2",                   // two values
        "fmc://set/x?app=a&key=k&value=v",                         // a path
    ] {
        #expect(SettingLink.parse(URL(string: link)!) == nil, "\(link)")
    }
    let long = String(repeating: "a", count: SettingLink.valueMax + 1)
    #expect(SettingLink.parse(URL(string: "fmc://set?app=a&key=k&value=\(long)")!) == nil)
    #expect(SettingLink.parse(URL(string: "fmc://set?app=a&key=k&value=\(long.dropLast())")!) != nil)
}

@Test func aSettingIsWhatStorageGetReads() throws {
    let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let store = KeyValueStore(root: root)
    let s = try #require(SettingLink.parse(URL(string: "fmc://set?app=ha-remote&key=ha.url&value=https://ha.example.net")!))
    try store.put(s.package, s.key, s.value)
    #expect(store.get("ha-remote", "ha.url") == Data("https://ha.example.net".utf8))
}
