import Foundation

/// The watch-wide accent color, kept by the App Loader (loader of 2026-12-18) and picked in the watch app `accent`.
/// The phone's choice goes into that app's store under key `accent`, the same store an `fmc://set` link writes; the
/// watch app reads it when it opens and applies it once. The palette mirrors `wp2_core::accent::COLORS` in
/// cmf-watch-sdk (docs/accent-color.md there).
public enum Accent {
    public static let package = "accent"
    public static let key = "accent"

    public struct Choice: Equatable, Sendable {
        public let name: String
        /// sRGB, nil for Follow face.
        public let rgb: UInt32?
    }

    public static let choices: [Choice] = [
        Choice(name: "Follow face", rgb: nil),
        Choice(name: "Orange", rgb: 0xFF4419),
        Choice(name: "Red", rgb: 0xFF4F6A),
        Choice(name: "Amber", rgb: 0xFFB000),
        Choice(name: "Green", rgb: 0x3DD68C),
        Choice(name: "Teal", rgb: 0x22CFE0),
        Choice(name: "Blue", rgb: 0x6AA2FF),
        Choice(name: "Violet", rgb: 0xB892FF),
        Choice(name: "Pink", rgb: 0xFF7FD0),
    ]

    /// The choice a stored value names, as the watch reads it: a name or "face" (any case), or 0 to 8.
    public static func choice(_ value: String) -> Int? {
        let v = value.trimmingCharacters(in: .whitespacesAndNewlines)
        if v.caseInsensitiveCompare("face") == .orderedSame { return 0 }
        if v.count == 1, let n = Int(v), choices.indices.contains(n) { return n }
        return choices.firstIndex { $0.name.caseInsensitiveCompare(v) == .orderedSame }
    }

    /// What the phone stores for a choice: its name.
    public static func value(_ choice: Int) -> Data? {
        choices.indices.contains(choice) ? Data(choices[choice].name.utf8) : nil
    }
}
