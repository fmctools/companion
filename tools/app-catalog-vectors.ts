// Regenerates ios/WireKit/Tests/WireKitTests/app-catalog-vectors.json from the site's own resolveCatalog, so the
// Store's categories and companion kinds on both phones are the Apps shelf's on fmc.tools: the published records as
// they are now, plus author lines ("Category: Games") and guesses for apps the site's table doesn't know.
//   FMC_FRONTEND=~/Developer/pet/fcm-group/fmc_frontend bun tools/app-catalog-vectors.ts > ios/WireKit/Tests/WireKitTests/app-catalog-vectors.json
const root = process.env.FMC_FRONTEND ?? `${process.env.HOME}/Developer/pet/fcm-group/fmc_frontend`;
const { resolveCatalog } = await import(`${root}/src/lib/modules/store/lib/app-catalog.ts`);

type Rec = { name: string; slug: string; summary: string; description: string };
const live: Rec[] = (await (await fetch("https://fmc.tools/api/collections/apps/records?perPage=200&fields=name,slug,summary,description")).json())
  .items.map((r: Rec) => ({ name: r.name, slug: r.slug, summary: r.summary ?? "", description: r.description ?? "" }));

const r = (name: string, slug: string, summary = "", description = ""): Rec => ({ name, slug, summary, description });
const made: Rec[] = [
  // an author's line beats the table
  r("Snake", "snake", "", "Intro.\n\nCategory: Health & Fitness\nCompanion: FMC Companion"),
  r("Tetris", "tetris", "", "- Category = music\n- companion: none"),
  r("Weather", "weather", "", "## Category: Navigation\nCompanion: custom\nCompanion link: <https://example.com/app>"),
  r("Odd", "odd", "", "Category: Cooking\nCompanion: maybe"),
  // the table by the listing's name when the slug is another
  r("Dot Tic-Tac-Toe", "ttt-2"),
  r("Home Assistant", "ha"),
  // unknown apps: the words decide
  r("Pong", "pong", "An arcade game for two"),
  r("Beat", "beat", "A podcast player"),
  r("Way", "way", "Turn-by-turn route on the wrist"),
  r("Talk", "talk", "Reply to a message"),
  r("Steps", "steps", "Sleep and workout log"),
  r("Clock", "clock", "A stopwatch"),
  r("Bridge", "bridge", "Needs the phone app", "Install the Android app first."),
  r("Ask", "ask", "Weather from FMC Companion"),
  r("Displayed", "displayed", "Shows the day"), // no \bplay\b inside "displayed"
  r("Gameplay", "gameplay", "Gameplay tips"), // nor \bgame\b inside "gameplay"
  r("Tea", "tea", "Turn the crown to set the timer"), // turning the crown is not navigation
];
const cases = [...live, ...made].map((rec) => ({ ...rec, expect: resolveCatalog(rec) }));
console.log(JSON.stringify(cases, null, 2));
