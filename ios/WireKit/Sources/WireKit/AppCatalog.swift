import Foundation

// A store app's category and what it needs on the phone, as the Apps shelf on fmc.tools has them (fmc_frontend
// src/lib/modules/store/lib/app-catalog.ts, resolveCatalog). The store's records carry free text only, so: a line the
// author wrote ("Category: Games", "Companion: Standalone"), else the site's table, else a guess from the words.
// Checked against app-catalog-vectors.json, made from the site's own code (tools/app-catalog-vectors.ts).
// ponytail: the table is the site's, copied; an app the site adds later falls to the guess until it is copied here.

public enum AppCategory: String, CaseIterable, Sendable {
    case healthFitness = "health-fitness", mediaAudio = "media-audio", navigationTransit = "navigation-transit",
         communicationAssistants = "communication-assistants", productivityUtilities = "productivity-utilities", games,
         watchFaces = "watch-faces"
}

public enum AppCompanion: String, CaseIterable, Sendable {
    case standalone, fmcCompanion = "fmc-companion", companionNeeded = "companion-needed"
}

public struct AppCatalogEntry: Equatable, Sendable {
    public var category: AppCategory
    public var companion: AppCompanion
    /// Where to get the companion app, when one is needed and it has a public home.
    public var companionURL: String?

    public init(category: AppCategory, companion: AppCompanion, companionURL: String? = nil) {
        (self.category, self.companion, self.companionURL) = (category, companion, companionURL)
    }
}

private let companionURLs = [
    "metrolist": "https://github.com/krtkygpta/metrolist",
    "music-controller": "https://github.com/boxmol71-gif/music-companion",
    "watch-music": "https://github.com/abdalrahmanmamdouh2004-svg/watch-menu",
    "watch-remote": "https://github.com/abdalrahmanmamdouh2004-svg/watch-menu",
    "watch-replies": "https://github.com/abdalrahmanmamdouh2004-svg/watch-menu",
    "ha-remote": "https://github.com/krtkygpta/ha-remote",
    "v-maps": "https://github.com/abdalrahmanmamdouh2004-svg/V-Maps",
    "vela-nav": "https://github.com/arunk140/esp32-vela",
]

private let table: [String: (AppCategory, AppCompanion)] = [
    "mood": (.healthFitness, .standalone), "trip-computer": (.healthFitness, .standalone),
    "metronome": (.mediaAudio, .standalone), "metrolist": (.mediaAudio, .companionNeeded),
    "music-controller": (.mediaAudio, .companionNeeded), "music": (.mediaAudio, .companionNeeded),
    "watch-music": (.mediaAudio, .companionNeeded),
    "v-maps": (.navigationTransit, .companionNeeded), "vela-nav": (.navigationTransit, .companionNeeded),
    "gemini-watch": (.communicationAssistants, .companionNeeded), "telegram": (.communicationAssistants, .standalone),
    "whatsapp": (.communicationAssistants, .companionNeeded), "watch-replies": (.communicationAssistants, .companionNeeded),
    "calendar": (.productivityUtilities, .fmcCompanion), "focus-timer": (.productivityUtilities, .standalone),
    "ha-remote": (.productivityUtilities, .companionNeeded), "markets": (.productivityUtilities, .fmcCompanion),
    "notes": (.productivityUtilities, .standalone), "prayer-times": (.productivityUtilities, .fmcCompanion),
    "reminders": (.productivityUtilities, .fmcCompanion), "site-calc": (.productivityUtilities, .standalone),
    "sketch": (.productivityUtilities, .standalone), "storage": (.productivityUtilities, .standalone),
    "tech-news": (.productivityUtilities, .fmcCompanion), "ui-gallery": (.productivityUtilities, .standalone),
    "vibration-lab": (.productivityUtilities, .standalone), "watch-remote": (.productivityUtilities, .companionNeeded),
    "weather": (.productivityUtilities, .fmcCompanion),
    "blackjack": (.games, .standalone), "blocks": (.games, .standalone), "connect-four": (.games, .standalone),
    "glitch": (.games, .standalone), "lake-cast": (.games, .standalone), "orbit": (.games, .standalone),
    "sky-hop": (.games, .standalone), "snake": (.games, .standalone), "spin-decide": (.games, .standalone),
    "tetris": (.games, .standalone), "tic-tac-toe": (.games, .standalone), "twenty48": (.games, .standalone),
    "vault-rush": (.games, .standalone), "word-guess": (.games, .standalone), "wrist-doom": (.games, .standalone),
    "face-clock": (.watchFaces, .standalone),
    "workout": (.healthFitness, .standalone), "reps": (.healthFitness, .standalone), "gym-log": (.healthFitness, .standalone),
    "race-pace": (.healthFitness, .standalone), "golf-scorecard": (.healthFitness, .standalone), "tennis-score": (.healthFitness, .standalone),
    "handwash": (.healthFitness, .standalone), "fall-alert": (.healthFitness, .fmcCompanion), "baby-log": (.healthFitness, .standalone),
    "nocturne": (.mediaAudio, .companionNeeded), "guitar-chords": (.mediaAudio, .standalone), "ringtone": (.mediaAudio, .fmcCompanion),
    "backtrack": (.navigationTransit, .standalone), "where-i-parked": (.navigationTransit, .standalone),
    "show-this": (.communicationAssistants, .standalone),
    "chess": (.games, .standalone), "cmf-gbc": (.games, .standalone), "cmf-doom": (.games, .standalone),
    "lights-out": (.games, .standalone), "double-up": (.games, .standalone), "code-breaker": (.games, .standalone),
    "slumber-cafe": (.games, .companionNeeded), "tiltmaze": (.games, .standalone),
    "pebble-carousel": (.watchFaces, .standalone),
]

/// Listing names → the table's slug, for records whose slug is another.
private let byName = [
    "Dot Tic-Tac-Toe": "tic-tac-toe", "Spin & Decide": "spin-decide", "Haptic Metronome": "metronome", "2048": "twenty48",
    "Home Assistant": "ha-remote", "UI Gallery": "ui-gallery", "Site Calculator": "site-calc", "Focus": "focus-timer",
    "Gemini AI": "gemini-watch", "V-maps": "v-maps", "Vela Nav": "vela-nav", "Music Controller": "music-controller",
    "Watch Music": "watch-music", "Watch Remote": "watch-remote", "Watch Replies": "watch-replies", "Metrolist": "metrolist",
    "Sky Hop": "sky-hop", "Orbit": "orbit", "Vibration Lab": "vibration-lab", "Storage": "storage", "Markets": "markets",
    "Prayer Times": "prayer-times", "Reminders": "reminders", "Tech News": "tech-news", "Weather": "weather", "Face Clock": "face-clock",
    "Calendar": "calendar", "Notes": "notes", "Glitch": "glitch", "Lake Cast": "lake-cast", "Blackjack": "blackjack",
    "Blocks": "blocks", "Connect Four": "connect-four", "Snake": "snake", "Tetris": "tetris", "Vault Rush": "vault-rush",
    "Word Guess": "word-guess", "Wrist Doom": "wrist-doom", "Sketch": "sketch", "Telegram": "telegram", "WhatsApp": "whatsapp",
]

private func key(_ s: String) -> String {
    String(s.lowercased().unicodeScalars.filter { ("a"..."z").contains($0) || ("0"..."9").contains($0) })
}

private let bySlugKey = Dictionary(table.map { (key($0.key), $0.value) }, uniquingKeysWith: { a, _ in a })
private let byNameKey = Dictionary(byName.compactMap { n, s in table[s].map { (key(n), $0) } }, uniquingKeysWith: { a, _ in a })

private func matches(_ pattern: String, _ s: String) -> Bool {
    s.range(of: pattern, options: [.regularExpression, .caseInsensitive]) != nil
}

private func stripping(_ pattern: String, _ s: String) -> String {
    s.replacingOccurrences(of: pattern, with: "", options: [.regularExpression, .caseInsensitive])
}

func parseCategory(_ line: String) -> AppCategory? {
    switch key(stripping(#"^category\s*[:=]\s*"#, line)) {
    case "healthfitness", "health", "fitness": .healthFitness
    case "mediaaudio", "media", "audio", "music": .mediaAudio
    case "navigationtransit", "navigation", "transit": .navigationTransit
    case "communicationassistants", "communication", "assistants": .communicationAssistants
    case "productivityutilities", "productivity", "utilities": .productivityUtilities
    case "games", "game": .games
    case "watchfaces", "watchface", "faces", "face": .watchFaces
    default: nil
    }
}

func parseCompanion(_ line: String) -> AppCompanion? {
    switch key(stripping(#"^companion\s*[:=]\s*"#, line)) {
    case "standalone", "none": .standalone
    case "fmccompanion", "fmc": .fmcCompanion
    case "companionneeded", "needed", "custom": .companionNeeded
    default: nil
    }
}

private func guessCompanion(_ text: String) -> AppCompanion {
    if matches("fmc companion", text) { return .fmcCompanion }
    if matches("companion|android app|iphone|phone app|phone half", text) { return .companionNeeded }
    return .standalone
}

private func guessCategory(_ text: String) -> AppCategory {
    if matches(#"\b(game|puzzle|arcade|score|play)\b"#, text) { return .games }
    if matches(#"\b(music|song|podcast|player|audio|volume|metronome)\b"#, text) { return .mediaAudio }
    if matches(#"\b(navigation|route|turn-by-turn|drive|map|gps|transit)\b"#, text) { return .navigationTransit }
    if matches(#"\b(chat|message|reply|assistant|telegram|whatsapp)\b"#, text) { return .communicationAssistants }
    if matches(#"\b(workout|health|fitness|sleep|meditation|speed|trip)\b"#, text) { return .healthFitness }
    return .productivityUtilities
}

/// A store record's category and companion kind: the author's line, else the site's table, else a guess.
public func resolveCatalog(name: String, slug: String, summary: String, description: String) -> AppCatalogEntry {
    var hintCategory: AppCategory?, hintCompanion: AppCompanion?, hintURL: String?
    for line in description.components(separatedBy: "\n") {
        let t = line.replacingOccurrences(of: #"^\s*(?:[-*]|#+)\s*"#, with: "", options: .regularExpression)
        if hintCategory == nil, matches(#"^category\s*[:=]"#, t) { hintCategory = parseCategory(t) }
        if hintCompanion == nil, matches(#"^companion\s*[:=]"#, t) { hintCompanion = parseCompanion(t) }
        if hintURL == nil, matches(#"^companion\s+link\s*[:=]"#, t),
           let r = t.range(of: #"https?://[^\s)>]+"#, options: .regularExpression) { hintURL = String(t[r]) }
    }
    let listed = (slug.isEmpty ? nil : bySlugKey[key(slug)]) ?? (name.isEmpty ? nil : byNameKey[key(name)])
    let all = [name, summary, description].filter { !$0.isEmpty }.joined(separator: " ")
    let companion = hintCompanion ?? listed?.1 ?? guessCompanion(all)
    // as the site: the table's keys keep their hyphens, the lookup doesn't
    let url = companion == .companionNeeded ? hintURL ?? companionURLs[key(slug)] ?? companionURLs[key(name)] : nil
    return AppCatalogEntry(category: hintCategory ?? listed?.0 ?? guessCategory(all), companion: companion, companionURL: url)
}
