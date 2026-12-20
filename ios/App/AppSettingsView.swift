import SwiftUI
import WireKit

/// The settings an app declares on its store page (`## Settings`, or the built-in copy for apps whose page doesn't
/// have one yet), shown from install: a label, a hint, the check the watch makes, and what happened on save.
struct DeclaredSettings: View {
    let package: String, title: String, specs: [SettingSpec]

    var body: some View {
        Section {
            ForEach(specs, id: \.key) { spec in
                if spec.isList {
                    ListSetting(package: package, title: title, spec: spec)
                } else {
                    DeclaredField(package: package, title: title, spec: spec)
                }
            }
        } header: {
            Text("Settings")
        } footer: {
            Text("\(title) reads these from your phone. They go to the watch over Bluetooth, so a password or token goes in Headers instead.")
        }
    }
}

/// What the store has for (package, key), as text; nil for no value or one that isn't text.
private func storedText(_ package: String, _ key: String) -> String? {
    PhoneServices.storage.get(package, key).flatMap { String(data: $0, encoding: .utf8) }
}

/// Under a field: why it wasn't saved, or whether the watch has the saved value yet.
private struct SaveResult: View {
    let package: String, key: String, title: String
    let problem: String?
    let saved: Bool

    var body: some View {
        if let problem {
            Text(problem).font(.footnote).foregroundStyle(.red)
        } else if saved {
            // the watch's next read sets this; look again every few seconds while the page is open
            TimelineView(.periodic(from: .now, by: 2)) { _ in
                if PhoneServices.storage.watchHas(package, key) == true {
                    Label("Saved. The watch has it.", systemImage: "checkmark.circle.fill")
                        .font(.footnote).foregroundStyle(.green)
                } else {
                    Label("Saved. \(title) on the watch picks it up the next time it opens.", systemImage: "checkmark.circle")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
    }
}

/// One text or address setting. Saved when the field loses focus, on Done, or when the page closes; cleared, it's
/// deleted. An address brings up its host's permission and Headers right under it.
struct DeclaredField: View {
    let package: String, title: String, spec: SettingSpec
    var onSaved: (String?) -> Void = { _ in }
    private var perms = Permissions.shared
    @State private var text = ""
    @State private var loaded = ""
    @State private var editable = true
    @State private var problem: String?
    @State private var saved = false
    @FocusState private var focused: Bool

    init(package: String, title: String, spec: SettingSpec, onSaved: @escaping (String?) -> Void = { _ in }) {
        (self.package, self.title, self.spec, self.onSaved) = (package, title, spec, onSaved)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(spec.label)
            TextField(spec.kind == .httpsAddress ? "https://" : String(localized: "Not set"), text: $text)
                .keyboardType(spec.kind == .httpsAddress ? .URL : .default)
                .textContentType(spec.kind == .httpsAddress ? .URL : nil)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.done)
                .focused($focused)
                .onSubmit(save)
                .disabled(!editable)
                .foregroundStyle(editable ? .primary : .secondary)
            if !spec.hint.isEmpty {
                Text(spec.hint).font(.footnote).foregroundStyle(.secondary)
            }
            SaveResult(package: package, key: spec.key, title: title, problem: problem,
                       saved: saved || (!loaded.isEmpty && PhoneServices.storage.watchHas(package, spec.key) != nil))
        }
        .padding(.vertical, 2)
        .onAppear(perform: load)
        .onChange(of: focused) { if !$1 { save() } }
        .onDisappear(perform: save)
        if let host = spec.host(Data(loaded.utf8)) {
            HostRows(package: package, title: title, host: host)
        }
    }

    private func load() {
        guard let stored = PhoneServices.storage.get(package, spec.key).map({ String(data: $0, encoding: .utf8) }) ?? "" else {
            editable = false
            problem = String(localized: "Holds data the app saved itself.")
            return
        }
        // one saved before tokens were refused: never shown, gone before the watch reads it again
        if looksSecret(stored) {
            PhoneServices.storage.delete(package, spec.key)
            problem = String(localized: "A token was saved here and has been deleted. Put it in Headers instead, and if it was shared anywhere, make a new one.")
            (text, loaded) = ("", "")
        } else {
            (text, loaded) = (stored, stored)
        }
    }

    private func save() {
        guard editable, text != loaded else { return }
        switch spec.check(text) {
        case .failure(let p):
            problem = p.message
        case .success(nil):
            PhoneServices.storage.delete(package, spec.key)
            PhoneServices.storage.noteSaved(package, spec.key)
            (text, loaded, problem, saved) = ("", "", nil, false)
            onSaved(nil)
        case .success(let value?):
            do {
                try PhoneServices.storage.put(package, spec.key, value)
                PhoneServices.storage.noteSaved(package, spec.key)
                let t = String(decoding: value, as: UTF8.self)
                (text, loaded, problem, saved) = (t, t, nil, true)
                onSaved(t)
            } catch {
                problem = String(localized: "Not saved: the app's storage on this phone is full.")
            }
        }
    }
}

/// The permission for an address's host and the headers its requests carry, under the address.
struct HostRows: View {
    let package: String, title: String, host: String
    private var perms = Permissions.shared

    init(package: String, title: String, host: String) { (self.package, self.title, self.host) = (package, title, host) }

    var body: some View {
        let cap = "http:\(host)"
        Toggle(isOn: Binding(get: { perms.grants(package)[cap] == true }, set: { perms.set(package, cap, $0) })) {
            VStack(alignment: .leading, spacing: 1) {
                Text("Allow requests")
                Text(host).font(.footnote).foregroundStyle(.secondary)
            }
        }
        NavigationLink(value: "headers:\(package)|\(host)") {
            LabeledContent("Headers") {
                let n = perms.headers(package, host).count
                Text(n == 0 ? String(localized: "None") : "\(n)")
            }
        }
    }
}

/// A setting that holds a list, one item per row. Saved on every change; empty deletes it, and the app uses its
/// built-in list.
struct ListSetting: View {
    let package: String, title: String, spec: SettingSpec
    private struct Row: Identifiable, Equatable { let id = UUID(); var text = "" }
    @State private var rows: [Row] = []
    @State private var problem: String?
    @State private var saved = false
    @State private var ready = false

    private var maxItems: Int? { if case .list(let n) = spec.kind { n } else { nil } }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(spec.label)
            if !spec.hint.isEmpty { Text(spec.hint).font(.footnote).foregroundStyle(.secondary) }
            SaveResult(package: package, key: spec.key, title: title, problem: problem,
                       saved: saved || (!rows.isEmpty && PhoneServices.storage.watchHas(package, spec.key) != nil))
        }
        .padding(.vertical, 2)
        .onAppear(perform: load)
        ForEach($rows) { $row in
            TextField("Item", text: $row.text)
                .autocorrectionDisabled()
                .submitLabel(.done)
        }
        .onDelete { rows.remove(atOffsets: $0) }
        .onMove { rows.move(fromOffsets: $0, toOffset: $1) }
        Button {
            rows.append(Row())
        } label: {
            Label("Add Item", systemImage: "plus.circle.fill")
        }
        .disabled(maxItems.map { rows.count >= $0 } ?? false)
        .onChange(of: rows) { if ready { save() } }
    }

    private func load() {
        guard !ready else { return }
        let stored = storedText(package, spec.key) ?? ""
        rows = stored.split(separator: "\n", omittingEmptySubsequences: true).map { Row(text: String($0)) }
        ready = true
    }

    private func save() {
        switch spec.check(items: rows.map(\.text)) {
        case .failure(let p):
            problem = p.message
        case .success(let value):
            let old = PhoneServices.storage.get(package, spec.key)
            problem = nil
            guard value != old else { return }
            if let value {
                do {
                    try PhoneServices.storage.put(package, spec.key, value)
                } catch {
                    problem = String(localized: "Not saved: the app's storage on this phone is full.")
                    return
                }
            } else {
                PhoneServices.storage.delete(package, spec.key)
            }
            PhoneServices.storage.noteSaved(package, spec.key)
            saved = true
        }
    }
}

/// Home Assistant on the watch (`ha-remote`): the address, the token, a test of both, and what the watch's status
/// row means.
struct HomeAssistantSetup: View {
    static let package = "ha-remote"
    let title: String, spec: SettingSpec
    private var perms = Permissions.shared
    @State private var host: String?
    @State private var token = ""
    @State private var testing = false
    @State private var result: (ok: Bool, text: String)?

    init(title: String, spec: SettingSpec) { (self.title, self.spec) = (title, spec) }

    /// The watch's notes, as its store page explains them.
    static let notes: [(String, String)] = [
        ("Set up in FMC Companion", "No address is saved on this phone."),
        ("Address needs https://", "The saved address doesn't start with https://. The phone only makes https requests."),
        ("Address too long", "The saved address is over 200 characters."),
        ("Allow on phone", "Allow requests is off for your Home Assistant address, and the phone is asking."),
        ("Turned off on phone", "Allow requests is turned off for your Home Assistant address."),
        ("Phone not answering", "The phone is out of range or asleep, or FMC Companion isn't running."),
        ("Can't reach Home Assistant", "The phone has no network, or Home Assistant didn't answer within 6 seconds."),
        ("Check the token", "Home Assistant refused the token, or it doesn't belong to an administrator."),
        ("Home Assistant error", "Home Assistant answered with an error."),
        ("No entity labeled watch", "No entity has the label watch yet."),
    ]

    var body: some View {
        Section {
            DeclaredField(package: Self.package, title: title, spec: spec) { saved in
                host = spec.host(saved.map { Data($0.utf8) })
                result = nil
            }
            if let host {
                VStack(alignment: .leading, spacing: 6) {
                    if hasToken(host) {
                        LabeledContent("Token", value: String(localized: "Saved"))
                    }
                    HStack {
                        SecureField(hasToken(host) ? String(localized: "Replace the token") : String(localized: "Long-lived access token"),
                                    text: $token)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .onSubmit { saveToken(host) }
                        Button("Save") { saveToken(host) }
                            .disabled(token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }
                Button {
                    Task { await test(host) }
                } label: {
                    HStack {
                        Text("Test")
                        if testing { Spacer(); ProgressView() }
                    }
                }
                .disabled(testing)
                if let result {
                    Label(result.text, systemImage: result.ok ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                        .font(.footnote)
                        .foregroundStyle(result.ok ? .green : .red)
                }
            }
        } header: {
            Text("Home Assistant")
        } footer: {
            Text("Make the token in Home Assistant under your profile, then Security, then Long-lived access tokens. It must belong to an administrator. It stays on this iPhone and never goes to the watch.")
        }
        .onAppear { host = spec.host(PhoneServices.storage.get(Self.package, spec.key)) }
        Section("What the watch says") {
            ForEach(Self.notes, id: \.0) { note, meaning in
                VStack(alignment: .leading, spacing: 2) {
                    Text(note)
                    Text(meaning).font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
    }

    private func hasToken(_ host: String) -> Bool {
        perms.headers(Self.package, host).contains { $0.name.caseInsensitiveCompare("Authorization") == .orderedSame }
    }

    /// As `Authorization: Bearer …` for the host, replacing one already there. A pasted "Bearer …" is taken as is.
    private func saveToken(_ host: String) {
        var t = token.trimmingCharacters(in: .whitespacesAndNewlines)
        token = ""
        if t.lowercased().hasPrefix("bearer ") { t = String(t.dropFirst(7)).trimmingCharacters(in: .whitespaces) }
        guard !t.isEmpty else { return }
        let rest = perms.headers(Self.package, host).filter { $0.name.caseInsensitiveCompare("Authorization") != .orderedSame }
        perms.setHeaders(Self.package, host, rest + [HTTPHeader(name: "Authorization", value: "Bearer \(t)")])
        result = nil
    }

    /// The watch's own requests, made from here: the API, then the template that lists the watch's entities.
    private func test(_ host: String) async {
        guard let base = storedText(Self.package, spec.key).map({ $0.hasSuffix("/") ? String($0.dropLast()) : $0 }),
              let api = URL(string: base + "/api/"), let template = URL(string: base + "/api/template") else { return }
        testing = true
        defer { testing = false }
        let allowed = perms.grants(Self.package)["http:\(host)"] == true
        let allow = allowed ? "" : " " + String(localized: "Turn on Allow requests above so the watch can use it.")
        do {
            let (code, _) = try await PhoneServices.shared.http(HTTPCall(method: "GET", url: api), package: Self.package)
            switch code {
            case 200: break
            case 401, 403:
                result = (false, String(localized: "Home Assistant refused the token. Save a new one above."))
                return
            default:
                result = (false, String(localized: "Home Assistant answered with error \(code). Check the address."))
                return
            }
            let body = Data(#"{"template":"{{ label_entities('watch') | count }}"}"#.utf8)
            let (tcode, tbody) = try await PhoneServices.shared.http(HTTPCall(method: "POST", url: template, body: body),
                                                                    package: Self.package)
            if tcode == 401 || tcode == 403 {
                result = (false, String(localized: "Connected, but the token's user isn't an administrator, and the watch needs one."))
            } else if tcode != 200 {
                result = (false, String(localized: "Connected, but Home Assistant answered with error \(tcode)."))
            } else {
                let n = Int(String(decoding: tbody, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)) ?? 0
                if n == 0 {
                    result = (false, String(localized: "Connected, but no entity has the label watch yet.") + allow)
                } else {
                    let shown = n > 10 ? String(localized: " The watch shows the first 10.") : ""
                    result = (allowed, String(localized: "Connected. \(n) entities have the label watch.") + shown + allow)
                }
            }
        } catch RPCStatus.tooLarge {
            result = (false, String(localized: "Home Assistant's answer was too large. Check the address."))
        } catch {
            result = (false, String(localized: "Couldn't reach Home Assistant at \(host) within 6 seconds."))
        }
    }
}
