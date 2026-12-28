import Foundation
import Testing
@testable import WireKit

// The same cases in Android's SettingsPageTest.
@Test func settingsPageHostsAndHeaders() {
    #expect(headerHost("HA.example.net") == "ha.example.net")
    for bad in ["", "https://a.b", "a.b/c", "a.b:8123", "a|b", "2001:db8::g", "[a.b]"] { #expect(headerHost(bad) == nil, "\(bad)") }
    #expect(headerHost("my_ha.local") == "my_ha.local", "an underscore in a local name")
    #expect(headerHost("[2001:DB8::1]") == "2001:db8::1" && headerHost("2001:db8::1") == "2001:db8::1", "IPv6, as URL.host gives it")
    #expect(headerHost("::ffff:192.0.2.1") == "::ffff:192.0.2.1")
    #expect(settingsHeader("Authorization", "Bearer x") == HTTPHeader(name: "Authorization", value: "Bearer x"))
    #expect(settingsHeader("X-Key", "") != nil)
    for (n, v) in [("", "v"), ("a b", "v"), ("a:", "v"), ("a", "x\r\nHost: y"), ("a", "ключ")] {
        #expect(settingsHeader(n, v) == nil, "\(n)")
    }
}

@Test func settingsPagePolicyComesFirst() throws {
    let d = settingsDocument("<script>page</script>")
    let policy = try #require(d.range(of: "Content-Security-Policy")), bridge = try #require(d.range(of: "window.fmc"))
    #expect(policy.lowerBound < d.range(of: "<script>")!.lowerBound)
    #expect(bridge.lowerBound < d.range(of: "<script>page")!.lowerBound)
    #expect(settingsPageURL("ha-remote").absoluteString
        == "https://raw.githubusercontent.com/fmctools/apps/main/apps/ha-remote/settings.html")
    #expect(settingsPageURL("agenda", figos: true).absoluteString
        == "https://raw.githubusercontent.com/fmctools/apps/main/figos/agenda/settings.html")
}

@Test func onlyAPageSavesLineBreaks() {
    #expect(settingValue("keys\nwallet") == nil)
    #expect(settingValue("keys\nwallet", lines: true) == Data("keys\nwallet".utf8))
    #expect(settingValue("a\rb", lines: true) == nil)
    #expect(settingValue("a\tb", lines: true) == nil)
}
