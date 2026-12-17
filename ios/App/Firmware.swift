import SwiftUI
import UIKit
import WireKit

// Firmware: what the watch runs (the patched stub and the App Loader) against what fmc.tools publishes (`firmwares`,
// kinds `patched`, `custom`, `stock` and `loader`), checked right after each connect. The user picks the firmware;
// updates are offered within the line last installed from here (`firmwareLine`). The App Loader updates from here over K; the
// patched firmware goes over the stock OTA (WireKit Ota.swift, as fmc.tools' flashFirmware).

@MainActor @Observable final class FirmwareModel {
    static let shared = FirmwareModel()

    struct Release {
        /// `patched` (FMC), `custom` (Cinder and the like) or `stock`
        let kind: String
        /// `firmwareLine`: a draft and its live record share one
        let line: String
        let name: String
        let version: String
        /// STUB_VERSION for the patched firmware
        let stub: Int
        let file: URL
        /// release notes, newest first (`firmwares.changelog`)
        var changelog: [Note] = []
    }

    struct Note: Decodable, Hashable {
        let version: String
        /// the patched firmware's stub; none for the App Loader
        var stub: Int?
        let notes: String
    }

    struct Check {
        /// one per line, newest record first (a moderator's draft over the live one): patched, custom, then stock
        var firmwares: [Release] = []
        var loader: Release?
        /// the store's loader package: its CRC tells whether the watch has it, and it is what Update installs
        var loaderPackage: Data?
        var loaderHeader: PackageHeader?
    }

    private(set) var check: Check?
    private(set) var checking = false
    private(set) var error: String?
    private(set) var progress: Double?
    /// The firmware update under way: what it is doing and, once the watch reports a percent, how far.
    private(set) var flash: Flash?
    private(set) var flashed = false

    /// The line last installed from here. The watch can't tell FMC from Cinder: both are stock 1.0.0.73 with a stub,
    /// and only the stub number goes over BLE. None yet: the patched line, FMC, as before the choice.
    /// ponytail: one for every watch; per watch id if someone keeps two watches on different lines
    private(set) var installedLine = UserDefaults.standard.string(forKey: "firmware-line")
    var line: String? { installedLine ?? check?.firmwares.first { $0.kind == "patched" }?.line }
    /// The newest release of that line: the only one Update offers.
    var firmware: Release? { check?.firmwares.first { $0.line == line } }

    struct Flash {
        /// the line being sent
        let line: String
        var step: LocalizedStringKey
        var percent: Int?
        var started = Date()

        /// From the watch's own percent: it skips what it has, so the rate is what counts.
        var left: Duration? {
            guard let percent, percent >= 2, percent < 100 else { return nil }
            let elapsed = Date().timeIntervalSince(started)
            return .seconds(elapsed / Double(percent) * Double(100 - percent))
        }
    }

    /// The store's loader differs from the one on the watch (or the watch has none).
    func loaderUpdate(_ state: LoaderState?) -> Bool {
        // the store's loader with the phone's app order in it: that is what Update installs
        guard let state, let pkg = check?.loaderPackage, let want = parseHeader(AppOrder.shared.patched(pkg)) else { return false }
        return state.loader?.crc != want.crc
    }

    /// The installed line has a newer stub than the watch.
    func firmwareUpdate(_ state: LoaderState?) -> Bool {
        guard let state, let fw = firmware, fw.kind != "stock" else { return false }
        return fw.stub > Int(state.stub.version)
    }

    /// For the installed line, what the firmware update brings (the entries newer than the watch's stub), or with none
    /// on offer what the installed stub brought; the newest entry for another line or a stock watch.
    func firmwareNotes(_ fw: Release, _ state: LoaderState?) -> [Note] {
        let notes = fw.changelog
        guard let state, fw.line == line else { return Array(notes.prefix(1)) }
        let stub = Int(state.stub.version)
        return firmwareUpdate(state) ? notes.filter { ($0.stub ?? 0) > stub } : notes.filter { $0.stub == stub }
    }

    /// The newest entry: the update on offer, or the installed loader when it is the store's.
    /// ponytail: the watch reports only the loader's CRC, so an older installed loader shows nothing of its own;
    /// a `crc` per entry if that matters
    var loaderNotes: [Note] { Array(check?.loader?.changelog.prefix(1) ?? []) }

    func updates(_ state: LoaderState?) -> Int { (loaderUpdate(state) ? 1 : 0) + (firmwareUpdate(state) ? 1 : 0) }

    /// `account`: a moderator's sign-in also lists the drafts, as fmc.tools does (fmc_pocketbase's list rule decides).
    func refresh(_ account: Account? = nil) async {
        guard !checking else { return }
        checking = true
        defer { checking = false }
        do {
            struct Page: Decodable { var items: [Record] }
            struct Record: Decodable { var id, collectionId, name, kind, version, image: String; var stub: Int; var published: Bool; var changelog: [Note]? }
            var url = Account.base.appending(path: "api/collections/firmwares/records")
            url.append(queryItems: [
                // the watch's own records: a Watch 3 Pro build is never offered to a Watch Pro 2, and the other way round
                .init(name: "filter", value: "device = '\(WatchModel.shared.device)' && (kind = 'patched' || kind = 'custom' || kind = 'stock' || kind = 'loader')"),
                // newest first by creation: a download bumps the live record's `updated`, which hid a moderator's draft
                .init(name: "sort", value: "-created"),
                .init(name: "fields", value: "id,collectionId,name,kind,version,image,stub,published,changelog"),
            ])
            var r = URLRequest(url: url)
            account?.authorize(&r)
            let (data, _) = try await URLSession.shared.data(for: r)
            let records = try JSONDecoder().decode(Page.self, from: data).items
            func release(_ r: Record) -> Release {
                Release(kind: r.kind, line: firmwareLine(kind: r.kind, name: r.name, version: r.version),
                        name: r.published || r.name.localizedCaseInsensitiveContains("draft") ? r.name : "\(r.name) (draft)", version: r.version, stub: r.stub,
                        file: Account.base.appending(path: "api/files/\(r.collectionId)/\(r.id)/\(r.image)"),
                        changelog: r.changelog ?? [])
            }
            // a record without an image (Cinder's live record before its first release) offers nothing
            var firmwares: [Release] = []
            for kind in ["patched", "custom", "stock"] {
                // stock newest version first; the others newest record first
                let ofKind = records.filter { $0.kind == kind && !$0.image.isEmpty }
                for r in kind == "stock" ? ofKind.sorted { $0.version.compare($1.version, options: .numeric) == .orderedDescending } : ofKind {
                    let fw = release(r)
                    if !firmwares.contains(where: { $0.line == fw.line }) { firmwares.append(fw) }
                }
            }
            var c = Check(firmwares: firmwares, loader: records.first { $0.kind == "loader" }.map(release))
            if let loader = c.loader {
                let (pkg, _) = try await URLSession.shared.data(from: loader.file)
                c.loaderPackage = pkg
                c.loaderHeader = parseHeader(pkg)
            }
            check = c
            error = nil
        } catch {
            self.error = String(localized: "Couldn't check for updates: \(error.localizedDescription)")
        }
    }

    /// A release over the stock OTA. The image is checked before connecting and the watch's model before the stock
    /// session opens (ota-image.ts checkOtaTarget): nothing goes out for a refused one. Once sent, its line is the
    /// one updates come from.
    func flashFirmware(_ fw: Release) async {
        guard flash == nil else { return }
        flash = Flash(line: fw.line, step: "Downloading the firmware…")
        flashed = false
        error = nil
        UIApplication.shared.isIdleTimerDisabled = true
        defer {
            flash = nil
            UIApplication.shared.isIdleTimerDisabled = false
        }
        do {
            let (image, _) = try await URLSession.shared.data(from: fw.file)
            // 57 MB of CRCs: off the main actor
            let info = try await Task.detached { try inspectOtaImage(image) }.value
            flash?.step = "Connecting to the watch…"
            try await FaceInstall.session(before: { link in try checkOtaTarget(info, watchName: link.watchName) }) {
                session, _ in
                await MainActor.run { self.flash?.step = "Sending the firmware…" }
                try await session.flashFirmware(image) { p in
                    Task { @MainActor in
                        if self.flash?.percent == nil { self.flash?.started = Date() }
                        self.flash?.percent = p
                    }
                }
            }
            DevLog.shared.log("Firmware sent: \(fw.line) \(fw.version)")
            Analytics.track("firmware_installed", ["kind": fw.kind])
            installedLine = fw.line
            UserDefaults.standard.set(fw.line, forKey: "firmware-line")
            flashed = true
        } catch {
            self.error = String(localized: "Couldn't update the firmware: \(error.localizedDescription)")
        }
    }

    /// The watch answered with the new firmware.
    func landed() {
        flashed = false
        DevLog.shared.log("Firmware installed: the watch answered with it")
    }

    /// One package over K (the loader or an app, into its own slot), with the RPC listener off meanwhile.
    static func install(_ pkg: Data, progress: @escaping @Sendable (Double) -> Void) async throws {
        try await k { _ = try await WireKit.install($0, package: pkg, progress: progress) }
    }

    static func remove(slot: Int) async throws {
        try await k { try await WireKit.remove($0, slot: slot) }
    }

    /// One K session of its own; the services' listener holds K, so it is off meanwhile.
    private static func k(_ body: @escaping @Sendable (any Requester) async throws -> Void) async throws {
        RPCListener.shared.stop()
        defer { RPCListener.shared.resume() }
        let link = BLELink()
        defer { link.disconnect() }
        try await link.connect()
        try await KLock.shared.run {
            let (session, _) = try await WatchModel.open(link)
            try await body(session)
        }
    }

    /// Installs the store's App Loader over K, then reads the watch again.
    func updateLoader(_ watch: WatchModel) async {
        guard let store = check?.loaderPackage else { return }
        let pkg = AppOrder.shared.patched(store)
        progress = 0
        defer { progress = nil }
        do {
            try await Self.install(pkg) { p in Task { @MainActor in self.progress = p } }
            DevLog.shared.log("App Loader installed (crc \(String(format: "%08x", parseHeader(pkg)?.crc ?? 0)))")
            Analytics.track("loader_installed")
            error = nil
            await watch.check()
        } catch InstallError.busy {
            // stub 6 takes the install behind a page and reloads it there (cmf-watch-sdk docs/abi-1.4.md): busy is
            // then only what is on screen
            error = (watch.loader?.stub.version ?? 0) >= 6
                ? String(localized: "An app or the Apps menu is open on the watch. Go back to the watch face, then try again.")
                : String(localized: "The App Loader is running on the watch. Close the Apps menu and any running app, and remove the watch app pages and widgets you added, then try again. Patched firmware with stub 6 or later doesn't need this.")
        } catch {
            self.error = String(localized: "Couldn't update the App Loader: \(error.localizedDescription)")
        }
    }
}

struct FirmwareView: View {
    @Environment(WatchModel.self) private var watch
    @Environment(Account.self) private var account
    private var model = FirmwareModel.shared
    /// the release the Install dialog is for
    @State private var confirmFlash: FirmwareModel.Release?
    @State private var notes: [FirmwareModel.Note]?

    var body: some View {
        let state = watch.loader
        List {
            Section {
                LabeledContent("Firmware") {
                    if watch.installing { Text("Installing…") }
                    else if let state { Text("Patched · stub \(state.stub.version)") }
                    else if case .checked = watch.phase { Text("Stock") }
                    else { Text("—") }
                }
                LabeledContent("App Loader") {
                    if let l = state?.loader { Text(String(format: "%08x", l.crc)).monospaced() }
                    else if state != nil { Text("Not installed") }
                    else { Text("—") }
                }
            } header: {
                Text("On the watch")
            } footer: {
                if !connected { Text("Connect on the Watch tab to read the watch.") }
            }

            Section {
                // the firmware to pick: Update for the installed line, Install for the others
                ForEach(model.check?.firmwares ?? [], id: \.line) { fw in
                    let installed = state != nil && fw.line == model.line && fw.kind != "stock"
                    // not LabeledContent: with a long name ("Cinder (draft …)") and a long "Install" (ru) it moved the
                    // button under the name; here the name wraps and the button keeps its place
                    HStack {
                        named(fw.name, fw.stub > 0 ? "\(fw.version) · stub \(fw.stub)" : fw.version, model.firmwareNotes(fw, state))
                        Spacer(minLength: 8)
                        if let f = model.flash, f.line == fw.line {
                            // in the button's place, as the App Loader's; the percent and time left are in the footer
                            if let p = f.percent { ProgressView(value: Double(p), total: 100).frame(width: 80) } else { ProgressView() }
                        } else if installed, !model.firmwareUpdate(state) {
                            Text("Up to date").foregroundStyle(.secondary).fixedSize()
                        } else if connected {
                            if installed {
                                Button("Update") { confirmFlash = fw }.buttonStyle(.borderedProminent)
                                    .disabled(model.progress != nil || model.flash != nil)
                                    .fixedSize()
                            } else {
                                Button("Install") { confirmFlash = fw }.buttonStyle(.bordered)
                                    .disabled(model.progress != nil || model.flash != nil)
                                    .fixedSize()
                            }
                        }
                    }
                }
                if let loader = model.check?.loader {
                    LabeledContent {
                        if model.loaderUpdate(state), model.progress == nil {
                            Button(state?.loader == nil ? "Install" : "Update") {
                                Task { await model.updateLoader(watch) }
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(model.check?.loaderPackage == nil)
                        } else if let p = model.progress {
                            ProgressView(value: p).frame(width: 80)
                        } else {
                            Text(state == nil ? "" : "Up to date").foregroundStyle(.secondary).fixedSize()
                        }
                    } label: {
                        named(loader.name, loader.version, model.loaderNotes)
                    }
                }
                Button {
                    Task { await model.refresh(account) }
                } label: {
                    HStack {
                        Text("Check for updates")
                        Spacer()
                        if model.checking { ProgressView() }
                    }
                }
                .disabled(model.checking)
            } header: {
                Text("fmc.tools")
            } footer: {
                VStack(alignment: .leading, spacing: 6) {
                    if let f = model.flash {
                        flashStatus(f)
                    } else if watch.installing {
                        Text("The watch is installing the update and restarts by itself, which takes a few minutes. The app reads it every 20 seconds until it's back.")
                    } else if model.flashed {
                        Text("Firmware sent, but the watch hasn't answered with it in 10 minutes. Check the watch, then connect again on the Watch tab.")
                    } else if model.firmwareUpdate(state) || (state == nil && connected) {
                        Text("The firmware is about 57 MB. Before installing: charge the watch, keep the phone next to it, and close Nothing X.")
                    }
                    if let error = model.error { Text(error).foregroundStyle(.red) }
                }
            }
        }
        .navigationTitle("Firmware")
        .sheet(isPresented: Binding { notes != nil } set: { if !$0 { notes = nil } }) {
            if let notes { notesSheet(notes) }
        }
        .alert("Close Nothing X first", isPresented: Binding { confirmFlash != nil } set: { if !$0 { confirmFlash = nil } },
               presenting: confirmFlash) { fw in
            // not tied to this screen: the wait goes on if the user leaves it
            Button("Install") {
                Task {
                    await model.flashFirmware(fw)
                    if model.flashed, await watch.awaitRestart(stub: UInt32(fw.stub)) { model.landed() }
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: { fw in
            switchWarning(fw, state)
                + Text("The watch talks to one app at a time. Close Nothing X (swipe it away in the app switcher), then install.\n\nThe watch should be charged and the phone next to it. Keep this screen open until the update is sent; the watch then installs it and restarts.\n\nAfterwards Nothing X may not see the watch. Then forget the watch in Bluetooth settings and add it again in Nothing X.")
        }
        .task { if model.check == nil { await model.refresh(account) } }
    }

    /// What a move to another line costs: the stock apps under custom firmware, a restart loop on Watch 3 Pro faces
    /// under older firmware (fmc.tools' rollbackRisk), ahead of the dialog's own text. Empty for an update within the
    /// installed line.
    private func switchWarning(_ fw: FirmwareModel.Release, _ state: LoaderState?) -> Text {
        var t = Text(verbatim: "")
        if fw.kind == "custom", fw.line != model.line || state == nil {
            t = t + Text("\(fw.name) is custom firmware: it hides most of the watch's stock apps, and the apps you install show in its app list. To get the stock apps back, install the patched firmware here.") + Text(verbatim: "\n\n")
        }
        if fw.kind == "stock" || fw.stub < Int(state?.stub.version ?? 0) {
            t = t + Text("Before installing stock or older firmware, switch to a built-in face and delete Watch 3 Pro faces with animated or data widgets from the watch: older firmware can restart in a loop on them.") + Text(verbatim: "\n\n")
        }
        return t
    }

    /// A release's name and version, with an (i) in front that opens its release notes.
    private func named(_ name: String, _ version: String, _ notes: [FirmwareModel.Note]) -> some View {
        HStack(spacing: 10) {
            Button { self.notes = notes } label: { Image(systemName: "info.circle") }
                .buttonStyle(.borderless)
                .accessibilityLabel("What's new")
            VStack(alignment: .leading, spacing: 1) {
                Text(name)
                Text(version).font(.footnote).foregroundStyle(.secondary)
            }
        }
    }

    private func notesSheet(_ notes: [FirmwareModel.Note]) -> some View {
        NavigationStack {
            List {
                if notes.isEmpty { Text("No release notes for this version.").foregroundStyle(.secondary) }
                ForEach(notes, id: \.self) { n in
                    Section(n.version) {
                        Text((try? AttributedString(markdown: n.notes, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace)))
                             ?? AttributedString(n.notes))
                    }
                }
            }
            .navigationTitle("What's new")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { self.notes = nil } }
        }
        .presentationDetents([.medium, .large])
    }

    private func flashStatus(_ f: FirmwareModel.Flash) -> some View {
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            if let p = f.percent {
                if let left = f.left {
                    Text("Sending the firmware: \(p)%, about \(left.formatted(.units(allowed: [.hours, .minutes, .seconds], width: .abbreviated, maximumUnitCount: 2))) left. Keep the phone next to the watch and this screen open.")
                } else {
                    Text("Sending the firmware: \(p)%. Keep the phone next to the watch and this screen open.")
                }
            } else {
                Text(f.step)
            }
        }
    }

    private var connected: Bool { if case .checked = watch.phase { true } else { false } }
}
