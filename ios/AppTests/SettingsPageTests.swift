import Testing
import WebKit
import WireKit
@testable import FMC_Companion

/// The bridge from inside a real web view: what a page can do, and that it can't get out.
@MainActor struct SettingsPageTests {
    let package = "settings-page-test"

    private func run(_ js: String, local: Bool = false, preview: Bool = false) async throws -> String? {
        let bridge = SettingsBridge(package: local || preview ? "local-page-test" : package, local: local, preview: preview)
        let v = bridge.webView("<title>loading</title><script>addEventListener('load', () => document.title = 'ready')</script>")
        for _ in 0..<200 where v.title != "ready" { try await Task.sleep(for: .milliseconds(50)) }
        #expect(v.title == "ready")
        return try await v.callAsyncJavaScript(js, contentWorld: .page) as? String
    }

    @Test func localSettings() async throws {
        PhoneServices.storage.clear("local-page-test")
        defer { PhoneServices.storage.clear("local-page-test") }
        let js = """
            const previous = await fmc.get("timer")
            await fmc.set("timer", "25")
            const result = [previous, await fmc.get("timer")]
            for (const call of [() => fmc.headers("example.net"), () => fmc.request("GET", "https://example.net/"),
                                () => fmc.logout("example.net")]) {
                try { await call() } catch (e) { result.push(e.message) }
            }
            return JSON.stringify(result)
            """
        let expected = #"[null,"25","denied","denied","denied"]"#
        #expect(try await run(js, preview: true) == expected)
        #expect(try await run(js, preview: true) == expected)
        #expect(try await run(js, local: true) == expected)
        #expect(try await run("return await fmc.get('timer')", local: true) == "25")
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

    /// The refusals that need no window and no network, and a sign-in's place among the headers.
    @Test func requestsAndSignIn() async throws {
        clean()
        defer { clean() }
        let login = try #require(OAuthLogin(reply: Data(#"{"access_token":"secret","refresh_token":"R"}"#.utf8),
                                            token: URL(string: "https://ha.example.net/auth/token")!, client: "c", now: .now))
        Permissions.shared.setHeader(package, "ha.example.net", HTTPHeader(name: "X-Key", value: "1"))
        Logins.shared.set(package, "ha.example.net", login)
        Permissions.shared.set(package, "http:no.example.net", false)
        let js = """
            const out = [], refused = async p => { try { return await p } catch (e) { return e.message } }
            const o = { authorize: "https://no.example.net/a", token: "https://no.example.net/t", client: "https://fmc.tools/" }
            out.push(await refused(fmc.request("GET", "http://no.example.net/")), await refused(fmc.request("GET", "https://no.example.net/")))
            out.push(await refused(fmc.login("no.example.net", { ...o, token: "http://no.example.net/t" })), await refused(fmc.login("no.example.net", o)))
            out.push(await fmc.headers("ha.example.net"))
            await fmc.logout("ha.example.net")
            out.push(await fmc.headers("ha.example.net"))
            return JSON.stringify(out)
            """
        #expect(try await run(js) == #"["invalid","denied","invalid","denied",["X-Key","Authorization"],["X-Key"]]"#)
        // a token set by hand takes over, and Reset forgets a sign-in
        Logins.shared.set(package, "ha.example.net", login)
        Permissions.shared.setHeader(package, "ha.example.net", HTTPHeader(name: "Authorization", value: "Bearer x"))
        #expect(Logins.shared.get(package, "ha.example.net") == nil)
        Logins.shared.set(package, "ha.example.net", login)
        Permissions.shared.reset(package)
        #expect(Logins.shared.get(package, "ha.example.net") == nil)
    }

    @Test func haptics() async throws {
        let out = try await run("""
            const out = [], refused = async p => { try { return await p } catch (e) { return e.message } }
            for (const kind of ["tap", "tick", "error", "buzz"]) out.push(await refused(fmc.haptic(kind)))
            return JSON.stringify(out)
            """)
        #expect(out == #"[null,null,null,"invalid"]"#)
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
