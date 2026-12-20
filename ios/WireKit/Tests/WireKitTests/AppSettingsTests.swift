import Foundation
import Testing
@testable import WireKit

let page = """
    Some text about the app.

    - **Not a setting** (`x`, list): a bullet before the heading

    ## Settings

    Set these on the app's page in FMC Companion.

    - **Home Assistant address** (`ha.url`, https address, up to 200 characters): where you open it.
    - **Things to check** (`items`, list of up to 6, up to 28 characters): one per row.
    - **Name** (`name`)
    - **Bad key** (`a/b`, list): skipped
    - plain bullet, not a setting

    ## Requirements

    - **Later** (`later`): not under Settings
    """

@Test func aBulletWrappedOntoTheNextLineIsOne() {
    let page = """
        Intro.

        ## Settings

        - **Things to check** (`items`, list of up to 6, up to 28 characters): one per row. Leave it empty for Keys, Wallet,
          Phone, Charger.
        - **Other** (`other`): plain.

        ## Requirements

        - Something
        """
    let specs = SettingSpec.parse(page)
    #expect(specs.map(\.key) == ["items", "other"])
    #expect(specs.first?.hint == "one per row. Leave it empty for Keys, Wallet, Phone, Charger.")
}

@Test func settingsComeFromTheStorePagesSettingsSection() {
    let specs = SettingSpec.parse(page)
    #expect(specs.map(\.key) == ["ha.url", "items", "name"])
    #expect(specs[0] == SettingSpec(key: "ha.url", label: "Home Assistant address", hint: "where you open it.",
                                    kind: .httpsAddress, maxLength: 200))
    #expect(specs[1].kind == .list(maxItems: 6) && specs[1].maxLength == 28 && specs[1].hint == "one per row.")
    #expect(specs[2] == SettingSpec(key: "name", label: "Name", hint: "", kind: .text))
    #expect(SettingSpec.parse("no settings here").isEmpty)
}

@Test func theStorePageWinsOverTheBuiltInCopy() {
    #expect(declaredSettings(package: "ha-remote", description: nil).map(\.key) == ["ha.url"])
    #expect(declaredSettings(package: "ha-remote", description: "## Settings\n- **A** (`other`)").map(\.key) == ["other"])
    #expect(declaredSettings(package: "nothing", description: "text").isEmpty)
    for (package, text) in builtInSettings {
        #expect(!SettingSpec.parse(text).isEmpty, "\(package)")
    }
}

@Test func anAddressIsCheckedAsTheWatchTakesIt() {
    let url = SettingSpec(key: "ha.url", label: "", hint: "", kind: .httpsAddress, maxLength: 30)
    #expect(url.check(" https://ha.example.net ") == .success(Data("https://ha.example.net".utf8)))
    #expect(url.check("") == .success(nil))
    #expect(url.check("http://homeassistant.local:8123") == .failure(.http))
    #expect(url.check("HTTP://x.example") == .failure(.http))
    #expect(url.check("ha.example.net") == .failure(.notAddress))
    #expect(url.check("https://") == .failure(.notAddress))
    #expect(url.check("https://a b.example") == .failure(.notAddress))
    #expect(url.check("https://" + String(repeating: "a", count: 23)) == .failure(.tooLong(30)))
    #expect(url.check(fakeJWT) == .failure(.token))
    #expect(url.host(Data("https://HA.example.net:8443/x".utf8)) == "ha.example.net")
    #expect(SettingSpec(key: "t", label: "", hint: "", kind: .text).host(Data("https://a.example".utf8)) == nil)
}

@Test func aListIsOneItemPerLine() {
    let list = SettingSpec(key: "items", label: "", hint: "", kind: .list(maxItems: 3), maxLength: 5)
    #expect(list.check(items: ["Keys", " ", "Phone "]) == .success(Data("Keys\nPhone".utf8)))
    #expect(list.check("Keys\n\nPhone") == .success(Data("Keys\nPhone".utf8)))
    #expect(list.check(items: ["", "  "]) == .success(nil))   // empty: delete, the app's own list comes back
    #expect(list.check(items: ["a", "b", "c", "d"]) == .failure(.tooMany(3)))
    #expect(list.check(items: ["toolong"]) == .failure(.itemTooLong(5)))
    #expect(list.check(items: ["a\tb"]) == .failure(.lineBreak))
}

@Test func aBadLinkSaysWhy() {
    func why(_ s: String) -> SettingLink.Problem? {
        if case .failure(let p) = SettingLink.check(URL(string: s)!) { return p }
        return nil
    }
    #expect(why("fmc://install?id=1") == .notALink)
    #expect(SettingLink.isSettingLink(URL(string: "fmc://set?key=k")!))
    #expect(why("fmc://set?key=k&value=v") == .app)
    #expect(why("fmc://set?app=a&key=a%2Fb&value=v") == .key)
    #expect(why("fmc://set?app=a&key=k") == .value)
    #expect(why("fmc://set?app=a&key=k&value=\(fakeJWT)") == .token)
    // a list in a link: one item per line
    let s = try? SettingLink.check(URL(string: "fmc://set?app=a&key=items&value=Keys%0APhone")!).get()
    #expect(s?.value == Data("Keys\nPhone".utf8))
}

@Test func thePageKnowsWhetherTheWatchHasTheValue() {
    let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let store = KeyValueStore(root: root)
    let t = Date(timeIntervalSince1970: 1_000_000)
    #expect(store.watchHas("a", "k") == nil)
    store.noteSaved("a", "k", at: t)
    #expect(store.watchHas("a", "k") == false)
    store.noteRead("a", "k", at: t.addingTimeInterval(5))
    #expect(store.watchHas("a", "k") == true)
    store.noteSaved("a", "k", at: t.addingTimeInterval(10))
    #expect(store.watchHas("a", "k") == false)
}

@Test func aValueFromALinkShowsBeforeTheAppAsks() throws {
    let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let store = KeyValueStore(root: root)
    try store.put("app", "token.url", Data("https://a.example".utf8))
    #expect(store.settings("app") == ["token.url"])
    store.noteWritten("app", "token.url")
    #expect(store.settings("app").isEmpty)
}

@Test func aLinkIsCheckedAgainstWhatTheAppDeclares() throws {
    let link = { (v: String) in try SettingLink.check(URL(string: "fmc://set?app=ha-remote&key=ha.url&value=\(v)")!).get() }
    let ha = declaredSettings(package: "ha-remote", description: nil)
    #expect(try link("https://ha.example.net").refusal(ha) == nil)
    #expect(try link("http://homeassistant.local:8123").refusal(ha) == SettingProblem.http.message)
    #expect(try link("https://" + String(repeating: "a", count: 200)).refusal(ha) == SettingProblem.tooLong(200).message)
    let other = try SettingLink.check(URL(string: "fmc://set?app=ha-remote&key=cache&value=x")!).get()
    #expect(other.refusal(ha) == SettingLink.Problem.key.message)
    // an app that declares nothing takes any key
    #expect(other.refusal([]) == nil)
    // a list from a link: one item per line, checked per item
    let list = try SettingLink.check(URL(string: "fmc://set?app=before-i-go&key=items&value=Keys%0AWallet")!).get()
    #expect(list.refusal(declaredSettings(package: "before-i-go", description: nil)) == nil)
}
