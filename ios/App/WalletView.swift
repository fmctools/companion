import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI
import WireKit

// Wallet's cards (WireKit WalletCards): added, fixed, put in order and deleted on the watch app's page, kept in its store
// as `card1`… where its `storage.get` reads them. After a change the running Wallet is told to sync (`w1s`); it says
// what it read (`w1r`). An `fmc://set` link for a card still lands in the same keys.

@MainActor @Observable final class WalletModel {
    static let shared = WalletModel()

    struct Entry: Identifiable, Equatable {
        let id = UUID()
        /// The value as stored.
        var value: Data
        var card: Result<WalletCard?, WalletProblem> { WalletCard.parse(value) }
    }

    /// The store's values in key order, empty places left out.
    private(set) var entries: [Entry] = []
    /// What became of the last change.
    private(set) var told: AppReach?
    /// Wallet's word after its last sync on the watch.
    private(set) var report: WalletReport?
    var problem: String?

    private var store: KeyValueStore { PhoneServices.storage }

    func load() {
        entries = WalletCards.keys.compactMap { store.get(WalletCards.package, $0) }
            .filter { $0 != Data("delete".utf8) }
            .map { Entry(value: $0) }
    }

    func add(_ card: WalletCard) {
        entries.append(Entry(value: card.value))
        save()
    }

    func replace(_ id: Entry.ID, with card: WalletCard) {
        guard let i = entries.firstIndex(where: { $0.id == id }) else { return }
        entries[i].value = card.value
        save()
    }

    func delete(_ offsets: IndexSet) {
        entries.remove(atOffsets: offsets)
        save()
    }

    func move(_ from: IndexSet, _ to: Int) {
        entries.move(fromOffsets: from, toOffset: to)
        save()
    }

    /// Into `card1`… in order, the keys after them deleted; then Wallet on the watch is told.
    private func save() {
        do {
            for (i, key) in WalletCards.keys.enumerated() {
                if i < entries.count {
                    if store.get(WalletCards.package, key) == entries[i].value { continue }
                    try store.put(WalletCards.package, key, entries[i].value)
                } else {
                    if store.get(WalletCards.package, key) == nil { continue }
                    store.delete(WalletCards.package, key)
                }
                store.noteSaved(WalletCards.package, key)
            }
            problem = nil
        } catch {
            problem = String(localized: "Not saved: Wallet's storage on this phone is full.")
            load()
            return
        }
        changed()
    }

    /// The cards on the phone changed (here or by a link): a running Wallet syncs now, a closed one when it opens.
    func changed() {
        load()
        report = nil
        told = nil
        Task {
            let reach = await RPCListener.shared.tell(WalletCards.package, WalletCards.changed)
            told = reach
            DevLog.shared.log("wallet: cards changed, \(reach)")
        }
    }

    /// A `w1r` from Wallet on the watch.
    func received(_ message: Data) {
        guard let r = WalletReport(message) else { return }
        report = r
        DevLog.shared.log("wallet: the watch has \(r.cards) cards, \(r.problems.compactMap { $0 }.count) not read")
    }

    static func text(_ p: WalletProblem) -> String {
        switch p {
        case .type: String(localized: "Saved without its code type and title.")
        case .code: String(localized: "No code.")
        case .long: String(localized: "The code is over 400 characters.")
        case .draw: String(localized: "Too long for Code 128 on the watch. QR or PDF417 holds more.")
        case .characters: String(localized: "Code 128 holds letters, digits and common symbols only.")
        case .title: String(localized: "Titles go up to 24 characters, without a |.")
        }
    }

    static func name(_ k: WalletKind) -> String {
        switch k {
        case .qr: "QR"
        case .code128: "Code 128"
        case .pdf417: "PDF417"
        }
    }
}

/// The sections on Wallet's page: the cards and what the watch made of them.
struct WalletSections: View {
    private var model = WalletModel.shared
    @State private var editing: Editing?

    enum Editing: Identifiable {
        case new
        case entry(WalletModel.Entry.ID, WalletCard)
        var id: String {
            switch self {
            case .new: "new"
            case .entry(let id, _): id.uuidString
            }
        }
    }

    var body: some View {
        Section {
            ForEach(Array(model.entries.enumerated()), id: \.element.id) { i, entry in
                row(i, entry)
            }
            .onMove { model.move($0, $1) }
            .onDelete { model.delete($0) }
            Button {
                editing = .new
            } label: {
                Label("Add Card", systemImage: "plus")
            }
            .disabled(model.entries.count >= WalletCards.count)
        } header: {
            Text("Cards")
        } footer: {
            status
        }
        .onAppear { model.load() }
        .sheet(item: $editing) { e in
            switch e {
            case .new:
                WalletEditor(card: WalletCard(kind: .qr, title: "", code: ""), isNew: true) { model.add($0) }
            case .entry(let id, let card):
                WalletEditor(card: card, isNew: false) { model.replace(id, with: $0) }
            }
        }
    }

    @ViewBuilder private func row(_ i: Int, _ entry: WalletModel.Entry) -> some View {
        switch entry.card {
        case .success(let card?):
            Button {
                editing = .entry(entry.id, card)
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: card.kind == .qr ? "qrcode" : "barcode").font(.title2).frame(width: 32)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(card.title.isEmpty ? String(localized: "No title") : card.title)
                            .foregroundStyle(card.title.isEmpty ? .secondary : .primary)
                        Text(WalletModel.name(card.kind)).font(.footnote).foregroundStyle(.secondary)
                    }
                }
            }
            .tint(.primary)
            .contextMenu { moves(i) }
        case .success(nil):
            EmptyView()
        case .failure(let p):
            Button {
                editing = .entry(entry.id, WalletCard.repair(entry.value))
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: "exclamationmark.triangle.fill").font(.title2).frame(width: 32)
                        .foregroundStyle(Color.fmcDanger)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Card \(i + 1) can't be read").foregroundStyle(.primary)
                        Text(WalletModel.text(p)).font(.footnote).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Text("Fix").foregroundStyle(Color.accentColor)
                }
            }
            .tint(.primary)
            .contextMenu { moves(i) }
        }
    }

    @ViewBuilder private func moves(_ i: Int) -> some View {
        if i > 0 {
            Button { model.move([i], i - 1) } label: { Label("Move Up", systemImage: "arrow.up") }
        }
        if i < model.entries.count - 1 {
            Button { model.move([i], i + 2) } label: { Label("Move Down", systemImage: "arrow.down") }
        }
    }

    @ViewBuilder private var status: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let p = model.problem {
                Text(p).foregroundStyle(Color.fmcDanger)
            }
            if let r = model.report {
                if let (place, p) = r.problems.enumerated().first(where: { $0.element != nil }).map({ ($0.offset, $0.element!) }) {
                    Text("Wallet on the watch couldn't read card \(place + 1): \(WalletModel.text(p))")
                        .foregroundStyle(Color.fmcDanger)
                } else {
                    Text(r.cards == 1 ? "Synced: Wallet on the watch has 1 card." : "Synced: Wallet on the watch has \(r.cards) cards.")
                }
            } else {
                switch model.told {
                case .running?: Text("Sent to Wallet on the watch.")
                case .closed?: Text("Saved. Wallet takes it the next time it opens on the watch.")
                case .away?: Text("Saved. The watch isn't connected: Wallet takes it the next time it opens near this phone.")
                case nil: Text("Wallet on the watch reads these when it opens. Each sync sends them over Bluetooth, which anyone nearby can read.")
                }
            }
        }
    }
}

/// Add or fix one card: title, type, the code typed, pasted or scanned, and how the watch shows it.
struct WalletEditor: View {
    @State var card: WalletCard
    let isNew: Bool
    let done: (WalletCard) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var scanning = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Title", text: $card.title)
                    Picker("Type", selection: $card.kind) {
                        ForEach(WalletKind.allCases, id: \.self) { Text(WalletModel.name($0)).tag($0) }
                    }
                    .pickerStyle(.segmented)
                }
                Section {
                    TextField("Code", text: $card.code, axis: .vertical)
                        .font(.body.monospaced())
                        .lineLimit(1...6)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button {
                        scanning = true
                    } label: {
                        Label("Scan Code", systemImage: "camera.viewfinder")
                    }
                } header: {
                    Text("Code")
                }
                Section {
                    WatchCardPreview(card: card)
                        .frame(maxWidth: .infinity)
                        .listRowBackground(Color.clear)
                } header: {
                    Text("On the watch")
                } footer: {
                    if let p = card.problem, !(p == .code && card.code.isEmpty) {
                        Text(WalletModel.text(p)).foregroundStyle(Color.fmcDanger)
                    }
                }
            }
            .navigationTitle(isNew ? "Add Card" : "Edit Card")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        card.title = card.title.trimmingCharacters(in: .whitespaces)
                        done(card)
                        dismiss()
                    }
                    .disabled(card.problem != nil)
                }
            }
            .sheet(isPresented: $scanning) {
                CodeScanner { kind, code in
                    card.kind = kind
                    card.code = code
                    scanning = false
                }
            }
        }
    }
}

/// The card as Wallet draws it: a white round screen, the title on top, the code below it.
struct WatchCardPreview: View {
    let card: WalletCard

    var body: some View {
        ZStack {
            Circle().fill(Color.black)
            Circle().fill(Color.white).padding(4)
            VStack(spacing: 10) {
                Text(card.title)
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(.black)
                    .lineLimit(1)
                    .frame(maxWidth: 120)
                if let image = Self.image(card) {
                    Image(decorative: image, scale: 1)
                        .interpolation(.none)
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(maxWidth: card.kind == .qr ? 120 : 170, maxHeight: card.kind == .qr ? 120 : 90)
                } else {
                    Text("Can't show this code").font(.footnote).foregroundStyle(.black)
                }
            }
            .padding(.top, 8)
        }
        .frame(width: 230, height: 230)
        .accessibilityElement()
        .accessibilityLabel(card.problem == nil ? "Preview of the card on the watch" : "No preview")
    }

    static func image(_ card: WalletCard) -> CGImage? {
        guard card.problem == nil else { return nil }
        let data = Data(card.code.utf8)
        let filter: CIFilter
        switch card.kind {
        case .qr:
            let f = CIFilter.qrCodeGenerator()
            f.message = data
            // the watch's level: M, or L when M needs more than version 13
            f.correctionLevel = "M"
            filter = f
        case .code128:
            let f = CIFilter.code128BarcodeGenerator()
            f.message = data
            f.quietSpace = 0
            filter = f
        case .pdf417:
            let f = CIFilter.pdf417BarcodeGenerator()
            f.message = data
            filter = f
        }
        guard let out = filter.outputImage else { return nil }
        return CIContext().createCGImage(out, from: out.extent)
    }
}

/// The camera, until it sees a QR, Code 128 or PDF417 code.
struct CodeScanner: View {
    let found: (WalletKind, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var allowed: Bool?

    var body: some View {
        NavigationStack {
            Group {
                switch allowed {
                case true?:
                    ScannerView(found: found).ignoresSafeArea()
                case false?:
                    ContentUnavailableView("Camera access is off", systemImage: "camera",
                                           description: Text("Turn on Camera for FMC Companion in Settings to scan a code."))
                case nil:
                    ProgressView()
                }
            }
            .navigationTitle("Scan Code")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
        }
        .task {
            switch AVCaptureDevice.authorizationStatus(for: .video) {
            case .authorized: allowed = true
            case .notDetermined: allowed = await AVCaptureDevice.requestAccess(for: .video)
            default: allowed = false
            }
        }
    }
}

private struct ScannerView: UIViewControllerRepresentable {
    let found: (WalletKind, String) -> Void

    func makeUIViewController(context: Context) -> ScannerController {
        let c = ScannerController()
        c.found = found
        return c
    }

    func updateUIViewController(_ c: ScannerController, context: Context) {}
}

final class ScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var found: ((WalletKind, String) -> Void)?
    private let session = AVCaptureSession()
    private var done = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let camera = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: camera),
              session.canAddInput(input) else { return }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr, .code128, .pdf417].filter(output.availableMetadataObjectTypes.contains)
        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.videoGravity = .resizeAspectFill
        preview.frame = view.bounds
        view.layer.addSublayer(preview)
        let session = session
        DispatchQueue.global(qos: .userInitiated).async { session.startRunning() }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        view.layer.sublayers?.first { $0 is AVCaptureVideoPreviewLayer }?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        let session = session
        DispatchQueue.global(qos: .userInitiated).async { session.stopRunning() }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !done, let code = objects.first as? AVMetadataMachineReadableCodeObject, let text = code.stringValue,
              !text.isEmpty else { return }
        let kind: WalletKind = switch code.type {
        case .code128: .code128
        case .pdf417: .pdf417
        default: .qr
        }
        done = true
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        found?(kind, text)
    }
}
