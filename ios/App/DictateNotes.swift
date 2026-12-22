import Foundation
import SwiftUI
import UniformTypeIdentifiers
import WireKit

private func dictateUTF8Prefix(_ text: String, _ max: Int) -> Data {
    var out = Data()
    for ch in text {
        let bytes = Data(String(ch).utf8)
        if out.count + bytes.count > max { break }
        out.append(bytes)
    }
    return out
}

private func dictateReadableDate(_ timestamp: String) -> String {
    let parser = ISO8601DateFormatter()
    guard let date = parser.date(from: timestamp) else { return String(timestamp.prefix(10)) }
    let formatter = DateFormatter()
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.dateFormat = "MMMM d, yyyy"
    formatter.timeZone = .current
    return formatter.string(from: date)
}

private func dictateSnippet(_ data: Data?) -> String {
    guard let data else { return "" }
    let text = String(decoding: data, as: UTF8.self)
    let date = try! NSRegularExpression(pattern: "^[A-Z][a-z]+ [0-9]{1,2}, [0-9]{4}$")
    for raw in text.drop(while: { $0 == "\u{FEFF}" }).split(whereSeparator: \.isNewline) {
        let line = raw.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        if line.isEmpty || line.hasPrefix("#") || line.hasPrefix("<!--") { continue }
        let range = NSRange(line.startIndex..<line.endIndex, in: line)
        if date.firstMatch(in: line, range: range) != nil { continue }
        return String(decoding: dictateUTF8Prefix(line, 48), as: UTF8.self)
    }
    return ""
}

private func dictateAppendSection(_ content: inout Data, _ timestamp: String, _ text: String) {
    if !content.isEmpty {
        if content.last != 10 { content.append(10) }
        content.append(10)
    }
    content.append(Data("\(dictateReadableDate(timestamp))\n\n\(text)\n".utf8))
}

actor DictateNotes {
    static let shared = DictateNotes()

    struct Status: Sendable {
        var folder: String?
        var pending = 0
        var failed = false
        var recovered = false
    }

    private struct Folder: Codable {
        let path: String
        let name: String
        let bookmark: Data

        func access<T>(_ action: (URL) throws -> T) throws -> T {
            var stale = false
            let url = try URL(resolvingBookmarkData: bookmark, bookmarkDataIsStale: &stale)
            guard !stale, url.startAccessingSecurityScopedResource() else { throw CocoaError(.fileReadNoPermission) }
            defer { url.stopAccessingSecurityScopedResource() }
            return try action(url)
        }
    }

    private struct Location: Codable {
        let folder: Folder
        let filename: String

        func read() throws -> Data? {
            try folder.access { directory in
                do {
                    return try coordinatedRead(directory.appendingPathComponent(filename)) { try Data(contentsOf: $0) }
                } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
                    return nil
                }
            }
        }
    }

    private struct Section: Codable {
        let operation: Data
        let time: String
        let text: String
    }

    private struct Transaction: Codable {
        let target: Location
        let base: Data?
        let content: Data
        let count: Int
        let old: Location?
        let original: Data?
    }

    private struct Note: Codable {
        let title: String
        var deleted: Bool?
        var sections: [Section] = []
        var recovery: Data
        var exported = 0
        var location: Location?
        var transaction: Transaction?
        var recovered = false
    }

    private struct Counter: Codable {
        let count: Int
    }

    private let fm = FileManager.default
    private var observers: [UUID: AsyncStream<Status>.Continuation] = [:]
    private var status = Status()

    private func directory() throws -> URL {
        var dir = try fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
            .appendingPathComponent("Dictate", isDirectory: true)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try dir.setResourceValues(values)
        return dir
    }

    private func load<T: Decodable>(_ type: T.Type, _ name: String) throws -> T? {
        let url = try directory().appendingPathComponent(name + ".json")
        do {
            return try JSONDecoder().decode(type, from: Data(contentsOf: url))
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return nil
        }
    }

    private func save<T: Encodable>(_ value: T, _ name: String) throws {
        try JSONEncoder().encode(value).write(to: directory().appendingPathComponent(name + ".json"), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private func ids() throws -> [String] {
        try fm.contentsOfDirectory(at: directory(), includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }
            .map { $0.deletingPathExtension().lastPathComponent }
            .filter { $0.count == 32 }
    }

    private func nextNumber() throws -> Int {
        var highest = (try? load(Counter.self, "counter"))?.count ?? 0
        for key in try ids() {
            guard let title = try load(Note.self, key)?.title else { continue }
            for prefix in ["Dicate #", "Dictate #"] where title.hasPrefix(prefix) {
                if let n = Int(title.dropFirst(prefix.count)) { highest = max(highest, n) }
            }
        }
        let next = highest + 1
        try save(Counter(count: next), "counter")
        return next
    }

    func start(_ selected: Data?) throws -> (operation: Data, note: Data) {
        if let selected {
            guard let note = try load(Note.self, selected.dictateHex), note.deleted != true else { throw RPCStatus.unavailable }
        }
        let id = UUID().uuid
        let operation = withUnsafeBytes(of: id) { Data($0) }
        return (operation, selected ?? operation)
    }

    func result(_ operation: Data) throws -> NoteResult? {
        let folder = try load(Folder.self, "folder")
        for id in try ids() {
            guard let note = try load(Note.self, id),
                  let index = note.sections.firstIndex(where: { $0.operation == operation }) else { continue }
            let pending = index >= note.exported || note.location?.folder.path != folder?.path
            return NoteResult(note: Data(dictateHex: id), pending: pending, text: note.sections[index].text)
        }
        return nil
    }

    func commit(_ operation: Data, note id: Data, text: String) throws -> NoteResult {
        if let result = try result(operation) { return result }
        let timestamp = ISO8601DateFormatter().string(from: Date())
        let key = id.dictateHex
        var note: Note
        if let saved = try load(Note.self, key) {
            note = saved
        } else {
            let title = "Dicate #\(try nextNumber())"
            note = Note(title: title, recovery: Data("# \(title)".utf8))
        }
        note.sections.append(Section(operation: operation, time: timestamp, text: text))
        try save(note, key)
        retry()
        return (try? result(operation)) ?? NoteResult(note: id, pending: true, text: text)
    }

    func browse(_ args: Data) throws -> [Data] {
        let a = [UInt8](args)
        guard let folder = try load(Folder.self, "folder"), let step = a.first else { throw RPCStatus.unavailable }
        func number(_ at: Int) -> Int { (0..<4).reduce(0) { $0 | Int(a[at + $1]) << ($1 * 8) } }
        if step == 6 || step == 9 {
            guard a.count == 5 else { throw RPCStatus.badRequest }
            let detailed = step == 9
            let entries = try folder.access { dir in
                try coordinatedRead(dir) { root in
                    try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: [.isRegularFileKey, .contentModificationDateKey])
                        .filter { ["md", "txt", "markdown"].contains($0.pathExtension.lowercased()) &&
                            (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
                        .sorted { lhs, rhs in
                            let l = (try? lhs.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                            let r = (try? rhs.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                            return l == r ? lhs.lastPathComponent < rhs.lastPathComponent : l > r
                        }
                }
            }
            var known: [String: String] = [:]
            for key in try ids() {
                if let note = try load(Note.self, key), note.deleted != true, let place = note.location, place.folder.path == folder.path {
                    known[place.filename] = key
                }
            }
            let count = UInt32(entries.count)
            var records = [Data((0..<4).map { UInt8(truncatingIfNeeded: count >> ($0 * 8)) })]
            for url in entries.dropFirst(number(1)).prefix(15) {
                let key: String
                if let existing = known[url.lastPathComponent] { key = existing }
                else {
                    let uuid = UUID().uuid
                    key = withUnsafeBytes(of: uuid) { Data($0) }.dictateHex
                    var note = Note(title: url.lastPathComponent, recovery: Data())
                    note.location = Location(folder: folder, filename: url.lastPathComponent)
                    try save(note, key)
                }
                let title = dictateUTF8Prefix(url.lastPathComponent, 48)
                if !detailed { records.append(Data(dictateHex: key) + title); continue }
                let prefix = try folder.access { directory in
                    try coordinatedRead(directory.appendingPathComponent(url.lastPathComponent)) { file in
                        let handle = try FileHandle(forReadingFrom: file)
                        defer { try? handle.close() }
                        return try handle.read(upToCount: 4096) ?? Data()
                    }
                }
                let line = Data(dictateSnippet(prefix).utf8)
                records.append(Data(dictateHex: key) + Data([UInt8(title.count)]) + title + Data([UInt8(line.count)]) + line)
            }
            return records
        }
        guard (step == 7 && a.count == 21) || (step == 8 && a.count == 17) else { throw RPCStatus.badRequest }
        let key = Data(a[1..<17]).dictateHex
        guard var note = try load(Note.self, key), let place = note.location,
              place.folder.path == folder.path else { throw RPCStatus.unavailable }
        let active = Location(folder: folder, filename: place.filename)
        if step == 8 {
            note.deleted = true
            try save(note, key)
            do {
                try folder.access { dir in
                    try coordinatedWrite(dir.appendingPathComponent(place.filename), options: .forDeleting) { try fm.removeItem(at: $0) }
                }
            } catch {
                note.deleted = false
                try save(note, key)
                throw error
            }
            return []
        }
        guard let data = try active.read(), String(data: data, encoding: .utf8) != nil else { throw RPCStatus.unavailable }
        var start = number(17)
        guard start <= data.count else { throw RPCStatus.badRequest }
        while start > 0 && start < data.count && data[start] & 0xc0 == 0x80 { start -= 1 }
        var end = min(start + 2400, data.count)
        while end < data.count && data[end] & 0xc0 == 0x80 { end -= 1 }
        var records = [Data([end < data.count ? 1 : 0] + (0..<4).map { UInt8(truncatingIfNeeded: UInt32(start) >> ($0 * 8)) })]
        for at in stride(from: start, to: end, by: 120) { records.append(Data(data[at..<min(at + 120, end)])) }
        return records
    }

    func select(_ url: URL) -> Status {
        do {
            guard url.startAccessingSecurityScopedResource() else { throw CocoaError(.fileReadNoPermission) }
            defer { url.stopAccessingSecurityScopedResource() }
            let bookmark = try url.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil)
            try save(Folder(path: url.standardizedFileURL.path, name: url.lastPathComponent, bookmark: bookmark), "folder")
            return retry()
        } catch {
            status.failed = true
            publish()
            return status
        }
    }

    @discardableResult
    func retry() -> Status {
        do {
            let folder = try load(Folder.self, "folder")
            status = Status(folder: folder?.name)
            for id in try ids() {
                guard var note = try load(Note.self, id), note.deleted != true else { continue }
                if let folder {
                    do { try export(id, &note, to: folder) }
                    catch { status.failed = true }
                }
                status.pending += note.location?.folder.path == folder?.path
                    ? note.sections.count - note.exported : note.sections.count
                status.recovered = status.recovered || note.recovered
            }
        } catch {
            status.failed = true
        }
        status.failed = status.failed || status.pending > 0
        publish()
        return status
    }

    func updates() -> AsyncStream<Status> {
        let id = UUID()
        let (stream, continuation) = AsyncStream.makeStream(of: Status.self, bufferingPolicy: .bufferingNewest(1))
        observers[id] = continuation
        continuation.yield(status)
        continuation.onTermination = { _ in Task { await self.removeObserver(id) } }
        return stream
    }

    private func removeObserver(_ id: UUID) { observers.removeValue(forKey: id) }

    private func publish() {
        for observer in observers.values { observer.yield(status) }
    }

    private func export(_ id: String, _ note: inout Note, to folder: Folder) throws {
        if let transaction = note.transaction, transaction.target.folder.path != folder.path {
            do {
                if try deliver(transaction) { note.recovered = true }
                try finish(id, &note, transaction)
            } catch {
                note.recovered = true
                note.transaction = nil
                try save(note, id)
            }
        }
        if note.transaction == nil {
            let old = note.location
            let moving = old.map { $0.folder.path != folder.path } ?? false
            if !moving && old != nil && note.exported == note.sections.count { return }
            // Use a refreshed bookmark when the user grants access to the same folder again.
            let source = old.map { moving ? $0 : Location(folder: folder, filename: $0.filename) }
            let original: Data?
            if moving { original = try? source?.read() }
            else { original = try source?.read() }
            if old != nil && original == nil { note.recovered = true }
            var content = original ?? note.recovery
            for section in note.sections.dropFirst(note.exported) {
                dictateAppendSection(&content, section.time, section.text)
            }
            let updating = !moving && original != nil
            let target = if updating, let source { source } else { try destination(folder, note.title) }
            note.transaction = Transaction(target: target, base: updating ? original : nil, content: content,
                                           count: note.sections.count, old: moving && original != nil ? old : nil,
                                           original: original)
            try save(note, id)
        }
        guard let transaction = note.transaction else { return }
        let target = Location(folder: folder, filename: transaction.target.filename)
        var active = Transaction(target: target, base: transaction.base, content: transaction.content,
                                 count: transaction.count, old: transaction.old, original: transaction.original)
        do {
            if try deliver(active) { note.recovered = true }
        } catch let error as CocoaError where error.code == .fileWriteFileExists && active.base == nil {
            // A file may appear between planning a destination and opening it.
            let replacement = try destination(folder, note.title)
            active = Transaction(target: replacement, base: nil, content: active.content, count: active.count,
                                 old: active.old, original: active.original)
            note.transaction = active
            try save(note, id)
            if try deliver(active) { note.recovered = true }
        }
        try finish(id, &note, active)
        if note.exported < note.sections.count { try export(id, &note, to: folder) }
    }

    private func destination(_ folder: Folder, _ name: String) throws -> Location {
        try folder.access { directory in
            try coordinatedRead(directory) {
                let entries = try Set(fm.contentsOfDirectory(atPath: $0.path))
                var filename = name + ".md"
                var suffix = 1
                while entries.contains(filename) {
                    filename = "\(name)-\(suffix).md"
                    suffix += 1
                }
                return Location(folder: folder, filename: filename)
            }
        }
    }

    private func finish(_ id: String, _ note: inout Note, _ transaction: Transaction) throws {
        var saved = note
        saved.location = transaction.target
        saved.recovery = transaction.content
        saved.exported = transaction.count
        saved.transaction = nil
        try save(saved, id)
        note = saved
    }

    private func deliver(_ transaction: Transaction) throws -> Bool {
        let target = transaction.target
        try target.folder.access { directory in
            try coordinatedWrite(directory.appendingPathComponent(target.filename), options: .forReplacing) { url in
                let current: Data?
                do { current = try Data(contentsOf: url) }
                catch let error as CocoaError where error.code == .fileReadNoSuchFile { current = nil }
                if current == transaction.content { return }
                // A fresh write may have been interrupted after writing our note marker.
                let partial = current.map { bytes in
                    (bytes.starts(with: Data("# Dicate".utf8)) ||
                        bytes.starts(with: Data("# Dictate".utf8)) ||
                        bytes.starts(with: Data("<!-- Dicate note ".utf8)) ||
                        bytes.starts(with: Data("<!-- Dictate note ".utf8))) &&
                        bytes.contains(10) && transaction.content.starts(with: bytes)
                } ?? false
                guard current == transaction.base || partial else { throw CocoaError(.fileWriteFileExists) }
                try transaction.content.write(to: url, options: current == nil ? .withoutOverwriting : .atomic)
            }
        }
        guard try target.read() == transaction.content else { throw CocoaError(.fileWriteUnknown) }
        guard let old = transaction.old else { return false }
        do {
            return try old.folder.access { directory in
                try coordinatedWrite(directory.appendingPathComponent(old.filename), options: .forDeleting) { url in
                    let current: Data
                    do { current = try Data(contentsOf: url) }
                    catch let error as CocoaError where error.code == .fileReadNoSuchFile { return false }
                    guard current == transaction.original else { return true }
                    try fm.removeItem(at: url)
                    return false
                }
            }
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return false
        } catch let error as CocoaError where error.code == .fileReadNoPermission || error.code == .fileWriteNoPermission {
            return true
        }
    }
}

private func coordinatedRead<T>(_ url: URL, _ read: (URL) throws -> T) throws -> T {
    var error: NSError?
    var result: Result<T, Error>?
    NSFileCoordinator().coordinate(readingItemAt: url, error: &error) { item in
        result = Result { try read(item) }
    }
    if let error { throw error }
    guard let result else { throw CocoaError(.fileReadUnknown) }
    return try result.get()
}

private func coordinatedWrite<T>(_ url: URL, options: NSFileCoordinator.WritingOptions,
                                 _ write: (URL) throws -> T) throws -> T {
    var error: NSError?
    var result: Result<T, Error>?
    NSFileCoordinator().coordinate(writingItemAt: url, options: options, error: &error) { item in
        result = Result { try write(item) }
    }
    if let error { throw error }
    guard let result else { throw CocoaError(.fileWriteUnknown) }
    return try result.get()
}

private extension Data {
    var dictateHex: String { map { String(format: "%02x", $0) }.joined() }

    init(dictateHex: String) {
        self.init()
        var index = dictateHex.startIndex
        while index < dictateHex.endIndex {
            let next = dictateHex.index(index, offsetBy: 2)
            if let byte = UInt8(dictateHex[index..<next], radix: 16) { append(byte) }
            index = next
        }
    }
}

struct DictateStorageLocation: View {
    @State private var picker = false
    @State private var status = DictateNotes.Status()

    var body: some View {
        LabeledContent("Storage location", value: status.folder ?? String(localized: "No folder selected"))
            .font(.body)
            .task {
                for await update in await DictateNotes.shared.updates() { status = update }
            }
        Text("\(status.pending) pending exports")
            .font(.caption)
            .foregroundStyle(.secondary)
        if status.failed {
            Text("Couldn’t save to the selected folder")
                .font(.footnote)
                .foregroundStyle(Color.fmcWarning)
        }
        if status.recovered {
            Text("Recovered from Companion. Outside edits or old copies may remain.")
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
        Button("Choose folder") { picker = true }
            .buttonStyle(.primary)
            .fileImporter(isPresented: $picker, allowedContentTypes: [.folder]) { result in
                if let url = try? result.get() {
                    Task { status = await DictateNotes.shared.select(url) }
                }
            }
        Button("Retry exports") { Task { status = await DictateNotes.shared.retry() } }
            .buttonStyle(.secondary)
    }
}
