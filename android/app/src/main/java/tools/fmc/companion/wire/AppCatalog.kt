package tools.fmc.companion.wire

// A store app's category and what it needs on the phone, as the Apps shelf on fmc.tools has them (fmc_frontend
// src/lib/modules/store/lib/app-catalog.ts, resolveCatalog). The store's records carry free text only, so: a line the
// author wrote ("Category: Games", "Companion: Standalone"), else the site's table, else a guess from the words.
// Checked against app-catalog-vectors.json, made from the site's own code (tools/app-catalog-vectors.ts).
// ponytail: the table is the site's, copied; an app the site adds later falls to the guess until it is copied here.

enum class AppCategory(val id: String) {
    HEALTH_FITNESS("health-fitness"), MEDIA_AUDIO("media-audio"), NAVIGATION_TRANSIT("navigation-transit"),
    COMMUNICATION_ASSISTANTS("communication-assistants"), PRODUCTIVITY_UTILITIES("productivity-utilities"), GAMES("games"),
    WATCH_FACES("watch-faces")
}

enum class AppCompanion(val id: String) { STANDALONE("standalone"), FMC_COMPANION("fmc-companion"), COMPANION_NEEDED("companion-needed") }

/** [companionUrl]: where to get the companion app, when one is needed and it has a public home. */
data class AppCatalogEntry(val category: AppCategory, val companion: AppCompanion, val companionUrl: String? = null)

private val companionUrls = mapOf(
    "metrolist" to "https://github.com/krtkygpta/metrolist",
    "music-controller" to "https://github.com/boxmol71-gif/music-companion",
    "watch-music" to "https://github.com/abdalrahmanmamdouh2004-svg/watch-menu",
    "watch-remote" to "https://github.com/abdalrahmanmamdouh2004-svg/watch-menu",
    "watch-replies" to "https://github.com/abdalrahmanmamdouh2004-svg/watch-menu",
    "ha-remote" to "https://github.com/krtkygpta/ha-remote",
    "v-maps" to "https://github.com/abdalrahmanmamdouh2004-svg/V-Maps",
    "vela-nav" to "https://github.com/arunk140/esp32-vela",
)

private val table: Map<String, Pair<AppCategory, AppCompanion>> = run {
    val c = AppCategory.entries.associateBy { it.id }
    val s = AppCompanion.STANDALONE; val f = AppCompanion.FMC_COMPANION; val n = AppCompanion.COMPANION_NEEDED
    mapOf(
        "mood" to ("health-fitness" to s), "trip-computer" to ("health-fitness" to s),
        "metronome" to ("media-audio" to s), "metrolist" to ("media-audio" to n), "music-controller" to ("media-audio" to n),
        "music" to ("media-audio" to n), "watch-music" to ("media-audio" to n),
        "v-maps" to ("navigation-transit" to n), "vela-nav" to ("navigation-transit" to n),
        "gemini-watch" to ("communication-assistants" to n), "telegram" to ("communication-assistants" to s),
        "whatsapp" to ("communication-assistants" to n), "watch-replies" to ("communication-assistants" to n),
        "calendar" to ("productivity-utilities" to f), "focus-timer" to ("productivity-utilities" to s),
        "ha-remote" to ("productivity-utilities" to n), "markets" to ("productivity-utilities" to f),
        "notes" to ("productivity-utilities" to s), "prayer-times" to ("productivity-utilities" to f),
        "reminders" to ("productivity-utilities" to f), "site-calc" to ("productivity-utilities" to s),
        "sketch" to ("productivity-utilities" to s), "storage" to ("productivity-utilities" to s),
        "tech-news" to ("productivity-utilities" to f), "ui-gallery" to ("productivity-utilities" to s),
        "vibration-lab" to ("productivity-utilities" to s), "watch-remote" to ("productivity-utilities" to n),
        "weather" to ("productivity-utilities" to f),
        "blackjack" to ("games" to s), "blocks" to ("games" to s), "connect-four" to ("games" to s), "glitch" to ("games" to s),
        "lake-cast" to ("games" to s), "orbit" to ("games" to s), "sky-hop" to ("games" to s), "snake" to ("games" to s),
        "spin-decide" to ("games" to s), "tetris" to ("games" to s), "tic-tac-toe" to ("games" to s),
        "twenty48" to ("games" to s), "vault-rush" to ("games" to s), "word-guess" to ("games" to s), "wrist-doom" to ("games" to s),
        "face-clock" to ("watch-faces" to s),
        "workout" to ("health-fitness" to s), "reps" to ("health-fitness" to s), "gym-log" to ("health-fitness" to s),
        "race-pace" to ("health-fitness" to s), "golf-scorecard" to ("health-fitness" to s), "tennis-score" to ("health-fitness" to s),
        "handwash" to ("health-fitness" to s), "fall-alert" to ("health-fitness" to f), "baby-log" to ("health-fitness" to s),
        "nocturne" to ("media-audio" to n), "guitar-chords" to ("media-audio" to s), "ringtone" to ("media-audio" to f),
        "backtrack" to ("navigation-transit" to s), "where-i-parked" to ("navigation-transit" to s),
        "show-this" to ("communication-assistants" to s),
        "chess" to ("games" to s), "cmf-gbc" to ("games" to s), "cmf-doom" to ("games" to s),
        "lights-out" to ("games" to s), "double-up" to ("games" to s), "code-breaker" to ("games" to s),
        "slumber-cafe" to ("games" to n), "tiltmaze" to ("games" to s),
        "pebble-carousel" to ("watch-faces" to s),
    ).mapValues { (_, v) -> c.getValue(v.first) to v.second }
}

/** Listing names → the table's slug, for records whose slug is another. */
private val byName = mapOf(
    "Dot Tic-Tac-Toe" to "tic-tac-toe", "Spin & Decide" to "spin-decide", "Haptic Metronome" to "metronome", "2048" to "twenty48",
    "Home Assistant" to "ha-remote", "UI Gallery" to "ui-gallery", "Site Calculator" to "site-calc", "Focus" to "focus-timer",
    "Gemini AI" to "gemini-watch", "V-maps" to "v-maps", "Vela Nav" to "vela-nav", "Music Controller" to "music-controller",
    "Watch Music" to "watch-music", "Watch Remote" to "watch-remote", "Watch Replies" to "watch-replies", "Metrolist" to "metrolist",
    "Sky Hop" to "sky-hop", "Orbit" to "orbit", "Vibration Lab" to "vibration-lab", "Storage" to "storage", "Markets" to "markets",
    "Prayer Times" to "prayer-times", "Reminders" to "reminders", "Tech News" to "tech-news", "Weather" to "weather", "Face Clock" to "face-clock",
    "Calendar" to "calendar", "Notes" to "notes", "Glitch" to "glitch", "Lake Cast" to "lake-cast", "Blackjack" to "blackjack",
    "Blocks" to "blocks", "Connect Four" to "connect-four", "Snake" to "snake", "Tetris" to "tetris", "Vault Rush" to "vault-rush",
    "Word Guess" to "word-guess", "Wrist Doom" to "wrist-doom", "Sketch" to "sketch", "Telegram" to "telegram", "WhatsApp" to "whatsapp",
)

private fun key(s: String) = s.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }

private val bySlugKey = table.entries.associate { key(it.key) to it.value }
private val byNameKey = byName.entries.mapNotNull { (n, s) -> table[s]?.let { key(n) to it } }.toMap()

private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

internal fun parseCategory(line: String) = when (key(line.replace(rx("^category\\s*[:=]\\s*"), ""))) {
    "healthfitness", "health", "fitness" -> AppCategory.HEALTH_FITNESS
    "mediaaudio", "media", "audio", "music" -> AppCategory.MEDIA_AUDIO
    "navigationtransit", "navigation", "transit" -> AppCategory.NAVIGATION_TRANSIT
    "communicationassistants", "communication", "assistants" -> AppCategory.COMMUNICATION_ASSISTANTS
    "productivityutilities", "productivity", "utilities" -> AppCategory.PRODUCTIVITY_UTILITIES
    "games", "game" -> AppCategory.GAMES
    "watchfaces", "watchface", "faces", "face" -> AppCategory.WATCH_FACES
    else -> null
}

internal fun parseCompanion(line: String) = when (key(line.replace(rx("^companion\\s*[:=]\\s*"), ""))) {
    "standalone", "none" -> AppCompanion.STANDALONE
    "fmccompanion", "fmc" -> AppCompanion.FMC_COMPANION
    "companionneeded", "needed", "custom" -> AppCompanion.COMPANION_NEEDED
    else -> null
}

private fun guessCompanion(t: String) = when {
    rx("fmc companion").containsMatchIn(t) -> AppCompanion.FMC_COMPANION
    rx("companion|android app|iphone|phone app|phone half").containsMatchIn(t) -> AppCompanion.COMPANION_NEEDED
    else -> AppCompanion.STANDALONE
}

private fun guessCategory(t: String) = when {
    rx("\\b(game|puzzle|arcade|score|play)\\b").containsMatchIn(t) -> AppCategory.GAMES
    rx("\\b(music|song|podcast|player|audio|volume|metronome)\\b").containsMatchIn(t) -> AppCategory.MEDIA_AUDIO
    rx("\\b(navigation|route|turn-by-turn|drive|map|gps|transit)\\b").containsMatchIn(t) -> AppCategory.NAVIGATION_TRANSIT
    rx("\\b(chat|message|reply|assistant|telegram|whatsapp)\\b").containsMatchIn(t) -> AppCategory.COMMUNICATION_ASSISTANTS
    rx("\\b(workout|health|fitness|sleep|meditation|speed|trip)\\b").containsMatchIn(t) -> AppCategory.HEALTH_FITNESS
    else -> AppCategory.PRODUCTIVITY_UTILITIES
}

/** A store record's category and companion kind: the author's line, else the site's table, else a guess. */
fun resolveCatalog(name: String, slug: String, summary: String, description: String): AppCatalogEntry {
    var category: AppCategory? = null; var companion: AppCompanion? = null; var url: String? = null
    for (line in description.split("\n")) {
        val t = line.replace(Regex("^\\s*(?:[-*]|#+)\\s*"), "")
        if (category == null && rx("^category\\s*[:=]").containsMatchIn(t)) category = parseCategory(t)
        if (companion == null && rx("^companion\\s*[:=]").containsMatchIn(t)) companion = parseCompanion(t)
        if (url == null && rx("^companion\\s+link\\s*[:=]").containsMatchIn(t)) url = Regex("https?://[^\\s)>]+").find(t)?.value
    }
    val listed = slug.takeIf { it.isNotEmpty() }?.let { bySlugKey[key(it)] } ?: name.takeIf { it.isNotEmpty() }?.let { byNameKey[key(it)] }
    val all = listOf(name, summary, description).filter { it.isNotEmpty() }.joinToString(" ")
    val kind = companion ?: listed?.second ?: guessCompanion(all)
    // as the site: the table's keys keep their hyphens, the lookup doesn't
    val link = if (kind == AppCompanion.COMPANION_NEEDED) url ?: companionUrls[key(slug)] ?: companionUrls[key(name)] else null
    return AppCatalogEntry(category ?: listed?.first ?: guessCategory(all), kind, link)
}
