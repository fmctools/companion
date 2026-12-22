import Testing
import WebKit
import WireKit
@testable import FMC_Companion

/// The bridge from inside a real web view: what a page can do, and that it can't get out.
@MainActor struct SettingsPageTests {
    let package = "settings-page-test"

    private func run(_ js: String) async throws -> String? {
        let bridge = SettingsBridge(package: package)
        let v = bridge.webView("<title>loading</title><script>addEventListener('load', () => document.title = 'ready')</script>")
        for _ in 0..<200 where v.title != "ready" { try await Task.sleep(for: .milliseconds(50)) }
        #expect(v.title == "ready")
        return try await v.callAsyncJavaScript(js, contentWorld: .page) as? String
    }

    private func clean() {
        PhoneServices.storage.clear(package)
        Permissions.shared.reset(package)
    }

    @Test func settingsAndHeaders() async throws {
        clean()
        defer { clean() }
        let out = try await run("""
            const out = [], refused = async p => { try { await p; return "ok" } catch (e) { return e.message } }
            out.push(await fmc.get("ha.url"))
            await fmc.set("ha.url", "https://ha.example.net")
            out.push(await fmc.get("ha.url"))
            out.push(await refused(fmc.set("ha.url", "Bearer abc")), await refused(fmc.set("../x", "v")))
            await fmc.setHeader("HA.example.net", "Authorization", "Bearer one")
            await fmc.setHeader("ha.example.net", "authorization", "Bearer two")
            out.push(await fmc.headers("ha.example.net"))
            out.push(await refused(fmc.setHeader("ha.example.net", "X", "a\\r\\nb: c")))
            return JSON.stringify(out)
            """)
        #expect(out == #"[null,"https://ha.example.net","token","invalid",["authorization"],"invalid"]"#)
        #expect(Permissions.shared.headers(package, "ha.example.net") == [HTTPHeader(name: "authorization", value: "Bearer two")])
        // the host waits for the user's answer, and Reset forgets the token
        #expect(Permissions.shared.isPending(package, "http:ha.example.net"))
        Permissions.shared.reset(package)
        #expect(Permissions.shared.headers(package, "ha.example.net").isEmpty)
    }

    @Test func noNetworkAndNoWayOut() async throws {
        let out = try await run("""
            const out = []
            try { await fetch("https://fmc.tools/"); out.push("fetched") } catch { out.push("blocked") }
            location.href = "https://fmc.tools/"
            await new Promise(r => setTimeout(r, 1000))
            out.push(location.href)
            return JSON.stringify(out)
            """)
        #expect(out == #"["blocked","about:blank"]"#)
    }
}
